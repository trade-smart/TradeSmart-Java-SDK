package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.cli.Cli;
import in.tradesmartonline.sdk.cli.CliIo;
import in.tradesmartonline.sdk.cli.Login;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The login command's sandbox switch (sdk-behaviour.md §6.6, §6.8): {@code --sandbox} and {@code
 * TRADESMART_ENVIRONMENT} on {@code login}, {@code token-path} and {@code logout}, with injected
 * input and output and an in-memory transport (nothing reaches a network).
 */
class CliSandboxTest {

  private static final String SANDBOX_ID = "SANDID1";
  private static final String PRODUCTION_ID = "PRODID1";
  private static final String APP = "synthetic-sandbox-app-key";
  private static final String SECRET = "synthetic-sandbox-secret-key";
  private static final String TOKEN = "synthetic-sandbox-token-0123456789";
  private static final String CODE = "synthetic-sandbox-code-42";
  private static final String PROG = Cli.PROG;
  private static final String SANDBOX_COMMAND = Environments.loginCommand(ApiEnvironment.SANDBOX);
  private static final String PRODUCTION_COMMAND =
      Environments.loginCommand(ApiEnvironment.PRODUCTION);
  private static final Instant NOW = Instant.parse("2026-11-26T10:00:00Z");
  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-26T15:30:00+05:30");

  @TempDir Path dir;

  private final Harness h = new Harness();
  private final Map<String, String> env = new HashMap<>();
  private final Deque<@Nullable String> answers = new ArrayDeque<>();
  private final List<String> questions = new ArrayList<>();
  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

  /** The standard error printed so far, at each prompt (what came before each question). */
  private final List<String> errAtPrompt = new ArrayList<>();

  // POSIX folder rules (XDG_CONFIG_HOME) on every host, as in CliLoginTest.
  private Platform platform = Platform.POSIX;

  private static final String VARIABLE_NOTE =
      "(selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to production, for your"
          + " live account)";
  private static final String LOGOUT = PROG + " logout";
  private static final String UNSET_FIRST = " (unset TRADESMART_ENVIRONMENT first)";

  /** {@code path} quoted as the login command quotes it in the commands it prints. */
  private String arg(Path path) {
    return Login.commandArg(path.toString(), platform);
  }

  /**
   * The logout command that removes a login of {@code held} ({@code sandbox}/{@code production}).
   */
  private String removal(Path file, String held) {
    return LOGOUT + (held.equals("sandbox") ? " --sandbox" : "") + " --token-file " + arg(file);
  }

  private String saveRefusal(Path file, String held) {
    return file
        + " holds a "
        + held
        + " login; use another --token-file, or remove it with: "
        + removal(file, held);
  }

  private String logoutRefusal(Path file, String held) {
    return file
        + " holds a "
        + held
        + " login; not removed; remove it with: "
        + removal(file, held);
  }

  private Path folder() {
    return dir.resolve("config").resolve("tradesmart");
  }

  private Path productionFile() {
    return folder().resolve("token.json");
  }

  private Path sandboxFile() {
    return folder().resolve("sandbox-token.json");
  }

  private Path productionKeys() {
    return folder().resolve("credentials.json");
  }

  private Path sandboxKeys() {
    return folder().resolve("sandbox-credentials.json");
  }

  private static String sandboxHost() {
    return URI.create(ClientConfig.SANDBOX_BASE_URL).getHost();
  }

  private void sandboxVariables() {
    env.put("TRADESMART_SANDBOX_CLIENT_ID", SANDBOX_ID);
    env.put("TRADESMART_SANDBOX_APP_KEY", APP);
    env.put("TRADESMART_SANDBOX_SECRET_KEY", SECRET);
  }

  private static String session() {
    return "{\"stat\":\"Ok\",\"access_token\":\""
        + TOKEN
        + "\",\"susertoken\":\""
        + TOKEN
        + "\",\"uid\":\""
        + SANDBOX_ID
        + "\",\"actid\":\""
        + SANDBOX_ID
        + "\",\"uname\":\"Test User\"}";
  }

  private int run(String... argv) {
    env.put("HOME", dir.resolve("home").toString());
    env.put("XDG_CONFIG_HOME", dir.resolve("config").toString());
    CliIo io =
        CliIo.builder()
            .env(env::get)
            .out(new PrintStream(outBytes, true, StandardCharsets.UTF_8))
            .err(new PrintStream(errBytes, true, StandardCharsets.UTF_8))
            .prompter(
                (question, echo) -> {
                  questions.add(question + (echo ? "" : " [hidden]"));
                  errAtPrompt.add(errBytes.toString(StandardCharsets.UTF_8));
                  return answers.isEmpty() ? null : answers.removeFirst();
                })
            .browser(uri -> false)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .platform(platform)
            .cwd(dir.resolve("work"))
            .wiring(h.wiring())
            .build();
    return Cli.run(List.of(argv), io);
  }

  private List<String> outLines() {
    return outBytes.toString(StandardCharsets.UTF_8).lines().toList();
  }

  private List<String> errLines() {
    return errBytes.toString(StandardCharsets.UTF_8).lines().toList();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> json(Path file) throws IOException {
    return (Map<String, Object>) JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8));
  }

  private static void saveLogin(Path file, String clientId, ApiEnvironment environment)
      throws IOException {
    TokenFile.write(
        file,
        new StoredLogin(clientId, Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)),
        environment);
  }

  // ---------------------------------------------------------------- login

  @Test
  void sandboxLoginSavesToTheSandboxFilesAndSaysSo() throws Exception {
    sandboxVariables();
    h.transport.reply(InMemoryTransport.ok(session()));
    answers.add("http://127.0.0.1:8080/callback?code=" + CODE);

    assertThat(run("login", "--sandbox", "--no-browser")).isZero();

    assertThat(outLines())
        .containsExactly(
            "SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.",
            "Open this URL in a browser and log in:",
            "https://" + sandboxHost() + "/OAuthlogin/authorize/oauth?client_id=" + APP,
            "Paste the `code` from the address bar after logging in (or the whole URL) and press"
                + " Enter.",
            "Logged in to the SANDBOX as Test User (SANDID1).",
            "The token is valid until 2026-11-27 06:00 IST"
                + " (TradeSmart tokens expire daily at 06:00 IST).",
            "Saved to "
                + sandboxFile()
                + "; TradeSmart.fromEnv() uses it when the config sets environment sandbox or"
                + " TRADESMART_ENVIRONMENT=sandbox.",
            "Remove the saved login with `" + PROG + " logout --sandbox`.");
    assertThat(errLines()).isEmpty();
    assertThat(h.transport.requests().get(0).uri().getHost()).isEqualTo(sandboxHost());
    Map<String, Object> saved = json(sandboxFile());
    assertThat(saved)
        .containsEntry("client_id", SANDBOX_ID)
        .containsEntry("environment", "sandbox");
    assertThat(List.copyOf(saved.keySet()).get(saved.size() - 1)).isEqualTo("environment");
    assertThat(productionFile()).doesNotExist();
    assertThat(productionKeys()).doesNotExist();
    assertThat(sandboxKeys()).as("keys from the environment are never saved").doesNotExist();
  }

  @Test
  void theVariableSelectsTheSandboxToo() throws Exception {
    sandboxVariables();
    env.put("TRADESMART_ENVIRONMENT", " Sandbox ");
    h.transport.reply(InMemoryTransport.ok(session()));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines().get(0))
        .isEqualTo("SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.");
    assertThat(outLines().get(1)).as("the variable chose the sandbox").isEqualTo(VARIABLE_NOTE);
    assertThat(sandboxFile()).exists();
    assertThat(productionFile()).doesNotExist();
  }

  @Test
  void theFlagWithTheVariableAlsoSandboxPrintsNoVariableNote() {
    sandboxVariables();
    env.put("TRADESMART_ENVIRONMENT", "sandbox");
    h.transport.reply(InMemoryTransport.ok(session()));
    answers.add(CODE);

    assertThat(run("login", "--sandbox", "--no-browser")).isZero();

    assertThat(outLines()).doesNotContain(VARIABLE_NOTE);
    assertThat(errLines()).doesNotContain(VARIABLE_NOTE);
  }

  @Test
  void aSandboxLoginToAnotherFileSaysWhenFromEnvUsesIt() {
    sandboxVariables();
    h.transport.reply(InMemoryTransport.ok(session()));
    answers.add(CODE);
    Path file = dir.resolve("other.json");

    assertThat(run("login", "--sandbox", "--no-browser", "--token-file", file.toString())).isZero();

    assertThat(outLines())
        .contains(
            "Saved to "
                + file
                + ". For TradeSmart.fromEnv() to use this file when the config sets environment"
                + " sandbox or TRADESMART_ENVIRONMENT=sandbox, set TRADESMART_SANDBOX_TOKEN_FILE"
                + " in the environment of your scripts:");
  }

  @Test
  void sandboxPromptsSaySandboxAndNameTheIgnoredProductionKeysRightBeforeEachPrompt() {
    env.put("TRADESMART_SANDBOX_CLIENT_ID", SANDBOX_ID);
    env.put("TRADESMART_CLIENT_ID", PRODUCTION_ID);
    env.put("TRADESMART_APP_KEY", "production-app-key");
    env.put("TRADESMART_SECRET_KEY", "production-secret-key");
    answers.add(APP);
    answers.add(SECRET);
    answers.add(CODE);
    h.transport.reply(InMemoryTransport.ok(session()));

    assertThat(run("login", "--sandbox", "--no-browser")).isZero();

    String appLine = "TRADESMART_APP_KEY is ignored in the sandbox; set TRADESMART_SANDBOX_APP_KEY";
    String secretLine =
        "TRADESMART_SECRET_KEY is ignored in the sandbox; set TRADESMART_SANDBOX_SECRET_KEY";
    assertThat(questions).startsWith("Sandbox app key:  [hidden]", "Sandbox secret key:  [hidden]");
    assertThat(errAtPrompt.get(0)).contains(appLine).doesNotContain(secretLine);
    assertThat(errAtPrompt.get(1)).contains(appLine, secretLine);
    assertThat(errLines())
        .as("the client id came from its sandbox variable: no client id line")
        .noneMatch(line -> line.startsWith("TRADESMART_CLIENT_ID"))
        .noneMatch(line -> line.contains("production-"));
  }

  @Test
  void savedSandboxKeysMeanNoIgnoredKeyLine() throws Exception {
    env.put("TRADESMART_SANDBOX_CLIENT_ID", SANDBOX_ID);
    env.put("TRADESMART_APP_KEY", "production-app-key");
    env.put("TRADESMART_SECRET_KEY", "production-secret-key");
    Files.createDirectories(folder());
    KeyFile.save(sandboxKeys(), SANDBOX_ID, APP, SECRET);
    answers.add(CODE);
    h.transport.reply(InMemoryTransport.ok(session()));

    assertThat(run("login", "--sandbox", "--no-browser")).isZero();

    assertThat(errLines()).noneMatch(line -> line.contains(" is ignored in the sandbox"));
  }

  @Test
  void productionLoginIsUnchangedAndWritesNoEnvironmentField() throws Exception {
    env.put("TRADESMART_CLIENT_ID", PRODUCTION_ID);
    env.put("TRADESMART_APP_KEY", APP);
    env.put("TRADESMART_SECRET_KEY", SECRET);
    h.transport.reply(InMemoryTransport.ok(session().replace(SANDBOX_ID, PRODUCTION_ID)));
    answers.add(CODE);

    assertThat(run("--no-browser")).isZero();

    assertThat(outLines())
        .contains(
            "Logged in as Test User (PRODID1).",
            "Saved to " + productionFile() + "; TradeSmart.fromEnv() uses it.",
            "Remove the saved login with `" + PROG + " logout`.")
        .doesNotContain(
            "SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.");
    assertThat(json(productionFile())).doesNotContainKey("environment");
    assertThat(h.transport.requests().get(0).uri().getHost())
        .isEqualTo("v2api.tradesmartonline.in");
  }

  @Test
  void sandboxIgnoresProductionVariables() {
    env.put("TRADESMART_CLIENT_ID", PRODUCTION_ID);
    env.put("TRADESMART_APP_KEY", APP);
    env.put("TRADESMART_SECRET_KEY", SECRET);

    assertThat(run("login", "--sandbox", "--no-browser")).isEqualTo(2);

    assertThat(errLines())
        .containsExactly(
            "TRADESMART_CLIENT_ID is ignored in the sandbox; set TRADESMART_SANDBOX_CLIENT_ID",
            "No client id given: pass --client-id or set TRADESMART_SANDBOX_CLIENT_ID.");
    assertThat(questions).containsExactly("Sandbox client id: ");
    assertThat(errAtPrompt.get(0))
        .as("named before the prompt")
        .contains("TRADESMART_CLIENT_ID is ignored in the sandbox");
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void aFirstSandboxLoginPointsToSupportInsteadOfOpeningAnAccount() {
    assertThat(run("login", "--sandbox", "--no-browser")).isEqualTo(2);

    assertThat(outLines())
        .containsExactly(
            "SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.",
            "No sandbox access yet? Email support@tradesmartonline.in or call 022 6120 8000.");
    assertThat(questions).containsExactly("Sandbox client id: ");
    assertThat(errLines())
        .as("no production variable set: no ignored line")
        .containsExactly(
            "No client id given: pass --client-id or set TRADESMART_SANDBOX_CLIENT_ID.");
  }

  @Test
  void typedKeysAreSavedInTheSandboxKeysFile() throws Exception {
    env.put("TRADESMART_SANDBOX_CLIENT_ID", SANDBOX_ID);
    answers.add(APP);
    answers.add(SECRET);
    answers.add(CODE);
    h.transport.reply(InMemoryTransport.ok(session()));

    assertThat(run("login", "--sandbox", "--no-browser")).isZero();

    assertThat(KeyFile.clientIds(sandboxKeys())).containsExactly(SANDBOX_ID);
    assertThat(productionKeys()).doesNotExist();
    assertThat(outLines())
        .anyMatch(
            line ->
                line.contains(
                    "Forget them with `"
                        + PROG
                        + " logout --sandbox --forget-keys --client-id "
                        + SANDBOX_ID
                        + "`."));
  }

  @Test
  void loginSandboxRefusesProductionFile() throws Exception {
    sandboxVariables();
    Path file = dir.resolve("copied.json");
    saveLogin(file, PRODUCTION_ID, ApiEnvironment.PRODUCTION);

    assertThat(run("login", "--sandbox", "--no-browser", "--token-file", file.toString()))
        .isEqualTo(2);

    assertThat(errLines()).containsExactly(saveRefusal(file, "production"));
    assertThat(questions).isEmpty();
    assertThat(h.transport.count()).isZero();
    assertThat(json(file)).doesNotContainKey("environment");
  }

  @Test
  void productionLoginRefusesASandboxFileBeforeAnyPromptOrRequest() throws Exception {
    env.put("TRADESMART_CLIENT_ID", PRODUCTION_ID);
    Path file = dir.resolve("sb.json");
    saveLogin(file, SANDBOX_ID, ApiEnvironment.SANDBOX);

    assertThat(run("login", "--no-browser", "--token-file", file.toString())).isEqualTo(2);

    assertThat(errLines()).containsExactly(saveRefusal(file, "sandbox"));
    assertThat(questions).isEmpty();
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void refusalsWhileTheVariableIsSetSayToUnsetItFirst() throws Exception {
    sandboxVariables();
    env.put("TRADESMART_ENVIRONMENT", "sandbox");
    Path file = dir.resolve("prod.json");
    saveLogin(file, PRODUCTION_ID, ApiEnvironment.PRODUCTION);

    assertThat(run("login", "--no-browser", "--token-file", file.toString())).isEqualTo(2);
    assertThat(outLines()).containsSubsequence(VARIABLE_NOTE);
    assertThat(errLines()).containsExactly(saveRefusal(file, "production") + UNSET_FIRST);

    outBytes.reset();
    errBytes.reset();
    assertThat(run("logout", "--token-file", file.toString())).isOne();
    assertThat(errLines())
        .as("the note first, on stderr")
        .containsExactly(VARIABLE_NOTE, logoutRefusal(file, "production") + UNSET_FIRST);
    assertThat(outLines()).isEmpty();

    // With --sandbox too: the suffix, never the note.
    for (String command : new String[] {"login", "logout"}) {
      outBytes.reset();
      errBytes.reset();
      int exit =
          command.equals("login")
              ? run(command, "--sandbox", "--no-browser", "--token-file", file.toString())
              : run(command, "--sandbox", "--token-file", file.toString());
      assertThat(exit).as(command).isEqualTo(command.equals("login") ? 2 : 1);
      String refusal =
          command.equals("login")
              ? saveRefusal(file, "production")
              : logoutRefusal(file, "production");
      assertThat(errLines()).as(command).containsExactly(refusal + UNSET_FIRST);
      assertThat(outLines()).as(command).doesNotContain(VARIABLE_NOTE);
    }
    assertThat(file).exists();
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void aRefusalWhoseQuotingWorksOnlyInPowerShellSaysSo() throws Exception {
    platform = Platform.WINDOWS;
    sandboxVariables();
    Path file = dir.resolve("a$b.json");
    saveLogin(file, PRODUCTION_ID, ApiEnvironment.PRODUCTION);

    assertThat(run("login", "--sandbox", "--no-browser", "--token-file", file.toString()))
        .isEqualTo(2);

    assertThat(arg(file)).startsWith("'");
    assertThat(errLines()).containsExactly(saveRefusal(file, "production") + " (PowerShell)");

    errBytes.reset();
    env.put("TRADESMART_ENVIRONMENT", "sandbox");
    assertThat(run("logout", "--token-file", file.toString())).isOne();
    assertThat(errLines())
        .containsExactly(
            VARIABLE_NOTE, logoutRefusal(file, "production") + " (PowerShell)" + UNSET_FIRST);
  }

  @Test
  void aForgetKeysHintWhoseQuotingWorksOnlyInPowerShellSaysSo() {
    platform = Platform.WINDOWS;
    env.put("TRADESMART_SANDBOX_CLIENT_ID", SANDBOX_ID);
    answers.add(APP);
    answers.add(SECRET);
    answers.add(CODE);
    h.transport.reply(InMemoryTransport.ok(session()));
    Path file = dir.resolve("a$b.json");

    assertThat(run("login", "--sandbox", "--no-browser", "--token-file", file.toString())).isZero();

    assertThat(outLines())
        .contains(
            "Forget them with `"
                + LOGOUT
                + " --sandbox --token-file "
                + arg(file)
                + " --forget-keys --client-id "
                + SANDBOX_ID
                + "` (PowerShell).");
  }

  @Test
  void aBadVariableIsAUsageErrorWithOnlyTheMessage() {
    env.put("TRADESMART_ENVIRONMENT", "uat");

    for (String command : new String[] {"login", "token-path", "logout"}) {
      outBytes.reset();
      errBytes.reset();
      assertThat(run(command)).as(command).isEqualTo(2);
      assertThat(errLines())
          .as(command)
          .containsExactly("TRADESMART_ENVIRONMENT must be 'production' or 'sandbox'");
      assertThat(outLines()).as(command).isEmpty();
    }
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void sandboxWithTheProductionVariableConflicts() {
    env.put("TRADESMART_ENVIRONMENT", "production");

    for (String command : new String[] {"login", "token-path", "logout"}) {
      outBytes.reset();
      errBytes.reset();
      assertThat(run(command, "--sandbox")).as(command).isEqualTo(2);
      assertThat(errLines())
          .as(command)
          .containsExactly(
              "--sandbox conflicts with TRADESMART_ENVIRONMENT=production; remove one");
      assertThat(outLines()).as(command).isEmpty();
    }
    assertThat(h.transport.count()).isZero();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void sandboxRefusesAKeysFileLinkedToTheProductionOne() throws Exception {
    sandboxVariables();
    Files.createDirectories(folder());
    KeyFile.save(productionKeys(), SANDBOX_ID, APP, SECRET);
    Files.createSymbolicLink(sandboxKeys(), productionKeys().getFileName());
    env.remove("TRADESMART_SANDBOX_APP_KEY");

    assertThat(run("login", "--sandbox", "--no-browser")).isEqualTo(2);

    assertThat(errLines()).hasSize(1);
    assertThat(errLines().get(0))
        .startsWith("Cannot use the saved keys: ")
        .contains("is a link to another environment's saved keys (credentials.json)");
    assertThat(h.transport.count()).isZero();
  }

  // ---------------------------------------------------------------- token-path and logout

  @Test
  void tokenPathNamesTheSandboxFileAndItsVariable() {
    assertThat(run("token-path", "--sandbox")).isZero();
    assertThat(outLines()).containsExactly(sandboxFile().toString());

    outBytes.reset();
    env.put("TRADESMART_TOKEN_FILE", dir.resolve("prod.json").toString());
    env.put("TRADESMART_SANDBOX_TOKEN_FILE", dir.resolve("sb.json").toString());
    assertThat(run("token-path", "--sandbox")).isZero();
    assertThat(outLines()).containsExactly(dir.resolve("sb.json").toString());

    assertThat(errLines()).as("--sandbox: no variable note").isEmpty();

    outBytes.reset();
    env.put("TRADESMART_ENVIRONMENT", "sandbox");
    assertThat(run("token-path")).isZero();
    assertThat(outLines()).containsExactly(dir.resolve("sb.json").toString());
    assertThat(errLines())
        .as("the note on stderr; stdout stays the path")
        .containsExactly(VARIABLE_NOTE);
  }

  @Test
  void sandboxLogoutRemovesTheSandboxLoginAndKeysOnly() throws Exception {
    saveLogin(sandboxFile(), SANDBOX_ID, ApiEnvironment.SANDBOX);
    saveLogin(productionFile(), PRODUCTION_ID, ApiEnvironment.PRODUCTION);
    KeyFile.save(sandboxKeys(), SANDBOX_ID, APP, SECRET);
    KeyFile.save(productionKeys(), PRODUCTION_ID, APP, SECRET);

    assertThat(run("logout", "--sandbox", "--forget-keys")).isZero();

    assertThat(sandboxFile()).doesNotExist();
    assertThat(sandboxKeys()).doesNotExist();
    assertThat(productionFile()).exists();
    assertThat(productionKeys()).exists();
    assertThat(outLines())
        .containsExactly(
            "Removed the saved login at " + sandboxFile() + ".",
            "Forgot the saved keys of every client id (SANDID1): removed " + sandboxKeys() + ".");
  }

  @Test
  void logoutRefusesAnotherEnvironmentsLoginAndRemovesNothing() throws Exception {
    Path file = dir.resolve("login.json");
    saveLogin(file, PRODUCTION_ID, ApiEnvironment.PRODUCTION);
    KeyFile.save(dir.resolve("sandbox-credentials.json"), SANDBOX_ID, APP, SECRET);

    assertThat(run("logout", "--sandbox", "--forget-keys", "--token-file", file.toString()))
        .isOne();

    assertThat(errLines()).containsExactly(logoutRefusal(file, "production"));
    assertThat(outLines()).isEmpty();
    assertThat(file).exists();
    assertThat(dir.resolve("sandbox-credentials.json")).as("keys are kept too").exists();
  }

  @Test
  void productionLogoutRemovesACopiedProductionLoginAtTheSandboxPath() throws Exception {
    // The way out the sandbox guide gives for a copied token.json.
    saveLogin(productionFile(), PRODUCTION_ID, ApiEnvironment.PRODUCTION);
    saveLogin(sandboxFile(), PRODUCTION_ID, ApiEnvironment.PRODUCTION);

    assertThat(run("logout", "--token-file", sandboxFile().toString())).isZero();

    assertThat(sandboxFile()).as("the copy was not removed").doesNotExist();
    assertThat(productionFile()).as("the production login was removed").exists();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aLooseModeLoginOfTheOtherEnvironmentIsJudged() throws Exception {
    sandboxVariables();
    saveLogin(sandboxFile(), PRODUCTION_ID, ApiEnvironment.PRODUCTION);
    Files.setPosixFilePermissions(sandboxFile(), PosixFilePermissions.fromString("rw-r--r--"));
    byte[] before = Files.readAllBytes(sandboxFile());

    assertThat(run("login", "--sandbox", "--no-browser")).isEqualTo(2);
    assertThat(errLines()).containsExactly(saveRefusal(sandboxFile(), "production"));
    assertThat(h.transport.count()).isZero();
    assertThat(Files.readAllBytes(sandboxFile())).isEqualTo(before);

    errBytes.reset();
    assertThat(run("logout", "--sandbox")).isOne();
    assertThat(errLines()).containsExactly(logoutRefusal(sandboxFile(), "production"));
    assertThat(sandboxFile()).exists();

    errBytes.reset();
    saveLogin(productionFile(), SANDBOX_ID, ApiEnvironment.SANDBOX);
    Files.setPosixFilePermissions(productionFile(), PosixFilePermissions.fromString("rw-r--r--"));
    assertThat(run("logout")).isOne();
    assertThat(errLines()).containsExactly(logoutRefusal(productionFile(), "sandbox"));
    assertThat(productionFile()).exists();
  }

  /**
   * A FIFO at {@code path} whose only writer comes {@code 3 s} late (a blocking read would wait).
   */
  private static Process fifoWithLateWriter(Path path) throws IOException, InterruptedException {
    Files.createDirectories(path.getParent());
    Process made = new ProcessBuilder("mkfifo", path.toString()).inheritIO().start();
    assertThat(made.waitFor()).isZero();
    return new ProcessBuilder("sh", "-c", "sleep 3; printf x > \"$1\"", "sh", path.toString())
        .start();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void loginSandboxDoesNotBlockOnAFifoTokenFile() throws Exception {
    Path fifo = dir.resolve("fifo.json");
    Process writer = fifoWithLateWriter(fifo);
    try {
      long start = System.nanoTime();
      int exit = run("login", "--sandbox", "--no-browser", "--token-file", fifo.toString());
      long millis = (System.nanoTime() - start) / 1_000_000;

      assertThat(millis).as("the judge waited on the FIFO").isLessThan(1500);
      assertThat(exit).isEqualTo(2); // no client id: the prompt answers nothing
      assertThat(errLines()).noneMatch(line -> line.contains(" holds a "));
    } finally {
      writer.destroyForcibly();
    }
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void logoutDoesNotBlockOnAFifoTokenFile() throws Exception {
    Path fifo = dir.resolve("fifo.json");
    Process writer = fifoWithLateWriter(fifo);
    try {
      long start = System.nanoTime();
      run("logout", "--token-file", fifo.toString());
      long millis = (System.nanoTime() - start) / 1_000_000;

      assertThat(millis).as("the judge waited on the FIFO").isLessThan(1500);
      assertThat(errLines()).noneMatch(line -> line.contains(" holds a "));
    } finally {
      writer.destroyForcibly();
    }
  }

  @Test
  void productionLogoutRefusesASandboxLogin() throws Exception {
    saveLogin(productionFile(), SANDBOX_ID, ApiEnvironment.SANDBOX);

    assertThat(run("logout")).isOne();

    assertThat(errLines()).containsExactly(logoutRefusal(productionFile(), "sandbox"));
    assertThat(productionFile()).exists();
  }

  @Test
  void helpListsTheSandboxOption() {
    assertThat(run("--help")).isZero();
    assertThat(String.join("\n", outLines()))
        .contains("--sandbox")
        .contains("TRADESMART_SANDBOX_TOKEN_FILE")
        .contains("TRADESMART_ENVIRONMENT=sandbox");
  }
}
