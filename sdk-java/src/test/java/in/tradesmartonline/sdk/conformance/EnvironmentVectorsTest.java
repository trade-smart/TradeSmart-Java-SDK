package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.cli.Cli;
import in.tradesmartonline.sdk.cli.Login;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCores;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.VectorCalls;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code environment.json} (sdk-behaviour.md §6.8, §4.2): the environment switch. The kinds of
 * case:
 *
 * <ul>
 *   <li>{@code resolve}: a config, optionally {@code TRADESMART_ENVIRONMENT}, through the
 *       constructor or {@code fromEnv}, of a client or a stream, and the warnings logged while it
 *       was built;
 *   <li>{@code variables}: which variables each environment reads (clients and streams), and the
 *       notes a {@code fromEnv} error ends with;
 *   <li>{@code token_file}: the default file names, and the token file's environment on read, save
 *       and logout;
 *   <li>{@code auth_note}, {@code server_auth} and {@code generate_session}: the environment note
 *       of an authentication refusal the server sent.
 * </ul>
 *
 * <p>The vectors' messages name the Python login and logout commands; this SDK's are {@code java
 * -jar tradesmart-<version>.jar login} and {@code ... logout}, so its messages are compared with
 * them mapped back to the Python ones. The environment is always an injected function (never the
 * real process environment). The vectors write the sandbox host as {@code <sandbox-host>} (and
 * {@code <SANDBOX-HOST>} in upper case); both are replaced in the input and the expected value.
 */
class EnvironmentVectorsTest {

  private static final Map<String, String> SYNTHETIC_CREDENTIALS =
      Map.of(
          "TRADESMART_CLIENT_ID", "PRODID1",
          "TRADESMART_ACCESS_TOKEN", "production-token-1",
          "TRADESMART_SANDBOX_CLIENT_ID", "SANDID1",
          "TRADESMART_SANDBOX_ACCESS_TOKEN", "sandbox-token-1");

  private static final List<String> ENV_NAMES = environmentNames();

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-10T04:00:00Z"), ZoneOffset.UTC);

  private static final String SANDBOX_HOST = URI.create(ClientConfig.SANDBOX_BASE_URL).getHost();

  /** The notes a {@code fromEnv} error may end with (§6.8), as the vectors write them. */
  private static final List<String> NOTES =
      List.of(
          " (selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to production, for"
              + " your live account)",
          " (a sandbox login exists at <path>; for the sandbox set environment sandbox or"
              + " TRADESMART_ENVIRONMENT=sandbox)",
          " (a sandbox login exists at <path>; for the sandbox set environment sandbox in the"
              + " config)");

  private static final String FOLDER_MARK = "<token-folder>";

  @TempDir Path dir;

  static Stream<Arguments> cases() {
    return VectorFiles.load("environment.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  private static List<String> environmentNames() {
    List<String> names = new ArrayList<>(List.of(Environments.VARIABLE));
    for (ApiEnvironment e : ApiEnvironment.values()) {
      Environments.Variables v = Environments.variables(e);
      names.addAll(
          List.of(v.clientId(), v.accessToken(), v.appKey(), v.secretKey(), v.tokenFile()));
    }
    return names;
  }

  /** {@code value} with the host marks replaced by the sandbox host. */
  private static @Nullable Object realHost(@Nullable Object value) {
    if (value instanceof String text) {
      return text.replace("<sandbox-host>", SANDBOX_HOST)
          .replace("<SANDBOX-HOST>", SANDBOX_HOST.toUpperCase(Locale.ROOT));
    }
    if (value instanceof Map<?, ?> map) {
      Map<Object, @Nullable Object> out = new LinkedHashMap<>();
      map.forEach((k, v) -> out.put(k, realHost(v)));
      return out;
    }
    if (value instanceof List<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      list.forEach(v -> out.add(realHost(v)));
      return out;
    }
    return value;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) throws IOException {
    Map<?, ?> input = (Map<?, ?>) realHost(c.input());
    assertThat(input).isNotNull();
    Map<String, Object> got =
        switch ((String) input.get("function")) {
          case "resolve" -> resolve(input);
          case "variables" -> variables(input);
          case "token_file" -> tokenFile(input);
          case "auth_note" -> authNote(input);
          case "server_auth" -> serverAuth(input);
          case "generate_session" -> generateSession(input);
          default -> throw new AssertionError("unknown function in " + name);
        };
    assertThat(got).isEqualTo(realHost(c.expected()));
  }

  // ------------------------------------------------------------------------- resolve

  /** The folders a client reads: the token file folders point into {@link #dir}, nothing else. */
  private Map<String, String> folders() throws IOException {
    Path home = Files.createDirectories(dir.resolve("home"));
    Map<String, String> env = new HashMap<>();
    env.put("HOME", home.toString());
    env.put("USERPROFILE", home.toString());
    env.put("XDG_CONFIG_HOME", dir.toString());
    env.put("APPDATA", dir.toString());
    return env;
  }

  private static ClientConfig config(Map<?, ?> given, Function<String, @Nullable String> env) {
    Map<String, @Nullable Object> settings = new LinkedHashMap<>();
    given.forEach((key, value) -> settings.put((String) key, javaValue(value)));
    return ClientConfig.fromMap(settings).toBuilder().environment(env).build();
  }

  private static @Nullable Object javaValue(@Nullable Object value) {
    if (value instanceof JsonNumber number) {
      String text = number.text();
      return text.matches("-?\\d+") ? (Object) Integer.valueOf(text) : Double.valueOf(text);
    }
    return value;
  }

  private Map<String, Object> resolve(Map<?, ?> input) throws IOException {
    String variable = (String) input.get("variable");
    boolean fromEnv = Boolean.TRUE.equals(input.get("from_env"));
    boolean stream = Boolean.TRUE.equals(input.get("stream"));
    Map<String, String> env = folders();
    env.putAll(SYNTHETIC_CREDENTIALS);
    if (variable != null) {
      // The constructor never reads it, even a bad one: it is in the injected environment too.
      env.put(Environments.VARIABLE, variable);
    }
    Harness h = new Harness();
    Map<String, Object> out = new LinkedHashMap<>();
    try {
      ClientConfig config = config((Map<?, ?>) input.get("config"), env::get);
      ClientConfig resolved;
      ApiEnvironment environment;
      if (stream) {
        StreamEngine.Seams seams =
            new StreamEngine.Seams(h.root.log(), () -> 1.0, Clock.systemUTC())
                .withRootLog(h.root.log());
        try (TradeSmartStream built =
            fromEnv
                ? TestStreams.syncFromEnv(config, new StreamListener() {}, seams)
                : TestStreams.sync("X", "tok", config, new StreamListener() {}, seams)) {
          resolved = TestStreams.config(built);
          environment = built.apiEnvironment();
        }
      } else {
        try (TradeSmart client =
            fromEnv
                ? TestClients.fromEnv(config, h.wiring())
                : TestClients.sync(
                    "X", TradeSmart.Options.builder().config(config).build(), h.wiring())) {
          resolved = client.config();
          environment = client.apiEnvironment();
        }
      }
      out.put("base_url", resolved.baseUrl());
      out.put("ws_url", resolved.wsUrl());
      out.put("authorize_url", resolved.authorizeUrl());
      out.put("script_master_base_url", resolved.scriptMasterBaseUrl());
      out.put("environment", environment.wire());
      out.put("warnings", warnings(h.root));
    } catch (ConfigurationException e) {
      out.clear();
      out.put("error", "ConfigurationError");
      out.put("message", e.getMessage());
    }
    return sorted(out);
  }

  /** The messages at WARN or above, in order. */
  private static List<String> warnings(CapturedLog log) {
    return log.lines().stream()
        .filter(l -> l.level().equals("WARN") || l.level().equals("ERROR"))
        .map(CapturedLog.Line::message)
        .toList();
  }

  // ------------------------------------------------------------------------- variables

  /** The vectors compare maps; the key order of a Java map is not part of the contract. */
  private static Map<String, Object> sorted(Map<String, Object> map) {
    return new java.util.TreeMap<>(map);
  }

  private Path tokenFolder() {
    return dir.resolve("tradesmart");
  }

  @SuppressWarnings("unchecked")
  private void writeSaved(Map<?, ?> saved) throws IOException {
    for (Map.Entry<?, ?> entry : saved.entrySet()) {
      Path folder = tokenFolder();
      Files.createDirectories(folder);
      if (Files.getFileAttributeView(folder, PosixFileAttributeView.class) != null) {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
      }
      Object existing = entry.getValue();
      writePrivate(
          folder.resolve((String) entry.getKey()),
          "not_json".equals(existing)
              ? "{not json"
              : JsonWriter.write(loginContent((Map<String, Object>) existing)));
    }
  }

  private Map<String, Object> variables(Map<?, ?> input) throws IOException {
    Map<String, String> env = folders();
    String folder = tokenFolder().toString();
    ((Map<?, ?>) input.get("set"))
        .forEach((k, v) -> env.put((String) k, ((String) v).replace(FOLDER_MARK, folder)));
    String variable = (String) input.get("variable");
    if (variable != null) {
      env.put(Environments.VARIABLE, variable);
    }
    Map<?, ?> saved = (Map<?, ?>) input.get("saved");
    writeSaved(saved == null ? Map.of() : saved);
    boolean stream = Boolean.TRUE.equals(input.get("stream"));
    Map<?, ?> given = (Map<?, ?>) input.get("config");
    ClientConfig config = config(given == null ? Map.of() : given, env::get);
    Map<String, Object> out = new LinkedHashMap<>();
    try {
      if (stream) {
        try (TradeSmartStream built = TradeSmartStream.fromEnv(config, new StreamListener() {})) {
          StreamEngine.Credentials sent = TestStreams.credentials(built);
          out.put("environment", built.apiEnvironment().wire());
          out.put("client_id", sent.clientId());
          out.put("access_token", sent.token().reveal());
        }
      } else {
        try (TradeSmart client = TradeSmart.fromEnv(config)) {
          ApiEnvironment environment = client.apiEnvironment();
          ResolvedCredentials resolved = resolved(env, EnvResolver.Kind.CLIENT, environment);
          out.put("environment", environment.wire());
          out.put("client_id", client.clientId());
          out.put("access_token", bearer(client));
          Secret app = resolved.appKey();
          Secret secret = resolved.secretKey();
          out.put("app_key", app == null ? null : app.reveal());
          out.put("secret_key", secret == null ? null : secret.reveal());
        }
      }
    } catch (ConfigurationException | AuthenticationException e) {
      String message = String.valueOf(e.getMessage());
      out.clear();
      out.put(
          "error",
          e instanceof AuthenticationException ? "AuthenticationError" : "ConfigurationError");
      out.putAll(named(message));
      out.put("ends_with", endsWith(message));
    }
    return sorted(out);
  }

  /** The pinned note {@code message} ends with ({@code <path>}: the default sandbox login). */
  private @Nullable String endsWith(String message) {
    String text = message.replace(tokenFolder().resolve("sandbox-token.json").toString(), "<path>");
    return NOTES.stream().filter(text::endsWith).findFirst().orElse(null);
  }

  private ResolvedCredentials resolved(
      Map<String, String> env, EnvResolver.Kind kind, ApiEnvironment environment) {
    return EnvResolver.resolve(env::get, Platform.current(), dir, CLOCK, kind, environment, true);
  }

  private static @Nullable String bearer(TradeSmart client) {
    try {
      return ClientCores.of(client).bearer();
    } catch (AuthenticationException e) {
      return null; // an App Key without a token builds a client; its first call names the reason
    }
  }

  /**
   * The names of the variables a message names, the environment of the login command it names and
   * how many times that command appears (never a second login hint).
   */
  private static Map<String, Object> named(String message) {
    List<String> found = ENV_NAMES.stream().filter(message::contains).sorted().toList();
    String login = null;
    if (message.contains(Environments.loginCommand(ApiEnvironment.SANDBOX))) {
      login = "sandbox";
    } else if (message.contains(Environments.loginCommand(ApiEnvironment.PRODUCTION))) {
      login = "production";
    }
    int count = 0;
    if (login != null) {
      ApiEnvironment environment =
          login.equals("sandbox") ? ApiEnvironment.SANDBOX : ApiEnvironment.PRODUCTION;
      String pattern = Pattern.quote(Environments.loginCommand(environment));
      if (environment == ApiEnvironment.PRODUCTION) {
        pattern += "(?! --sandbox)";
      }
      Matcher m = Pattern.compile(pattern).matcher(message);
      while (m.find()) {
        count++;
      }
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("names", found);
    out.put("login_for", login);
    out.put("login_count", new JsonNumber(String.valueOf(login == null ? 0 : count)));
    return out;
  }

  // ------------------------------------------------------------------------- token_file

  private static String inPythonWords(String text) {
    return text.replace(Cli.PROG + " login", "python -m tradesmart login")
        .replace(Cli.PROG + " logout", "python -m tradesmart logout");
  }

  private static ApiEnvironment environmentOf(Map<?, ?> input) {
    return "sandbox".equals(input.get("environment"))
        ? ApiEnvironment.SANDBOX
        : ApiEnvironment.PRODUCTION;
  }

  private static Map<String, Object> loginContent(Map<String, Object> extra) {
    Map<String, Object> content = new LinkedHashMap<>();
    content.put("client_id", "TEST123");
    content.put("access_token", "synthetic-token");
    content.put("issued_at", "2026-11-10T09:15:30+05:30");
    content.put("expires_at", "2026-11-11T06:00:00+05:30");
    content.putAll(extra);
    return content;
  }

  private static void writePrivate(Path file, String text) throws IOException {
    Files.writeString(file, text, StandardCharsets.UTF_8);
    if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> tokenFile(Map<?, ?> input) throws IOException {
    String operation = (String) input.get("operation");
    ApiEnvironment environment = environmentOf(input);
    Map<String, Object> out = new LinkedHashMap<>();
    if (operation.equals("default_path")) {
      Map<String, String> env = folders();
      ((Map<?, ?>) input.get("set")).forEach((k, v) -> env.put((String) k, (String) v));
      Path file = TokenFile.resolvePath(env::get, Platform.current(), dir, environment);
      // The default lies in the production default's folder; a variable names its own file.
      boolean inDefaultFolder = dir.resolve("tradesmart").equals(file.getParent());
      out.put("name", file.getFileName().toString());
      out.put("from", inDefaultFolder ? "default" : "variable");
      return sorted(out);
    }
    Path file = dir.resolve("token-file.json");
    if (operation.equals("keys_file_name")) {
      out.put("name", KeyFile.pathFor(file, environment).getFileName().toString());
      return sorted(out);
    }
    String placeholder = file.toString();
    // The path as one command-line argument, as the login command quotes it.
    String pathArg = Login.commandArg(placeholder, Platform.current());
    if (operation.equals("write")) {
      OffsetDateTime issued = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");
      TokenFile.write(
          file,
          new StoredLogin("TEST123", Secret.of("synthetic-token"), issued, Expiry.next(issued)),
          environment);
      Map<String, Object> data =
          (Map<String, Object>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
      out.put("keys", new ArrayList<>(data.keySet()));
      out.put("environment", data.get("environment"));
      return sorted(out);
    }
    Object existing = input.get("existing");
    if (existing != null) {
      writePrivate(
          file,
          "not_json".equals(existing)
              ? "{not json"
              : JsonWriter.write(loginContent((Map<String, Object>) existing)));
    }
    switch (operation) {
      case "read" -> {
        try {
          out.put("client_id", TokenFile.read(file, CLOCK, environment).orElseThrow().clientId());
        } catch (ConfigurationException e) {
          out.put("error", "invalid");
          out.put("message", inPythonWords(e.getMessage().replace(placeholder, "<path>")));
        }
      }
      case "save", "logout" -> {
        String variable = (String) input.get("variable");
        boolean variableSet = variable != null && !variable.isBlank();
        String problem =
            operation.equals("save")
                ? TokenFile.refuseSave(file, environment, pathArg, variableSet)
                : TokenFile.refuseLogout(file, environment, pathArg, variableSet);
        if (problem == null) {
          out.put("allowed", true);
        } else {
          out.put("error", "refused");
          out.put(
              "message",
              inPythonWords(problem.replace(pathArg, "<path-arg>").replace(placeholder, "<path>")));
        }
      }
      default -> throw new AssertionError("unknown operation " + operation);
    }
    return sorted(out);
  }

  // ------------------------------------------------------------------------- authentication

  private static Map<String, Object> authNote(Map<?, ?> input) {
    ClientConfig config =
        Environments.resolve(config((Map<?, ?>) input.get("config"), name -> null), false);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("note", Environments.authNote(config, "stream".equals(input.get("side"))));
    return out;
  }

  private static int status(Map<?, ?> input) {
    return Integer.parseInt(((JsonNumber) input.get("status")).text());
  }

  private static Map<String, Object> failure(Exception e) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("error", VectorCalls.errorName(e));
    out.put("message", e.getMessage());
    return sorted(out);
  }

  private static Map<String, Object> serverAuth(Map<?, ?> input) {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(status(input), (String) input.get("body")));
    ClientConfig config = config((Map<?, ?>) input.get("config"), name -> null);
    try (TradeSmart client =
        TestClients.sync(
            "TEST123",
            TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build(),
            h.wiring())) {
      client.margins();
    } catch (APIException e) {
      return failure(e);
    }
    throw new AssertionError("the reply was expected to fail");
  }

  private static Map<String, Object> generateSession(Map<?, ?> input) {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.status(status(input), (String) input.get("body")));
    ClientConfig config = config((Map<?, ?>) input.get("config"), name -> null);
    try (TradeSmart client =
        TestClients.sync(
            "TEST123",
            TradeSmart.Options.builder()
                .appKey("APPKEY-SYNTH")
                .secretKey("SECRET-SYNTH")
                .config(config)
                .build(),
            h.wiring())) {
      client.generateSession("synthetic-code");
    } catch (AuthenticationException e) {
      return failure(e);
    }
    throw new AssertionError("the reply was expected to fail");
  }
}
