package in.tradesmartonline.sdk.cli;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.KeyFileException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.SignupLink;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.SavedKeys;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.log.ServerText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The {@code login} command (sdk-behaviour.md §6.6-6.7) and the helpers {@code logout} shares: the
 * token file in use, the saved-keys refusals and the shell hints. It never prints the access token,
 * the secret key, the checksum or the login code.
 */
public final class Login {

  private static final String ENV_VAR = TokenFile.ENV_VAR;

  /** The first line of a sandbox login (§6.6, pinned in every SDK). */
  static final String SANDBOX_FIRST_LINE =
      "SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.";

  /** Replaces the account-opening line at a first sandbox login (§6.6, pinned in every SDK). */
  static final String SANDBOX_ACCESS_HINT =
      "No sandbox access yet? Email support@tradesmartonline.in or call 022 6120 8000.";

  /** What makes {@code fromEnv()} use the sandbox login (the saved line of a sandbox login). */
  private static final String SANDBOX_FROM_ENV_WHEN =
      "when the config sets environment sandbox or " + Environments.VARIABLE + "=sandbox";

  /** After a printed command whose quoting works only in PowerShell (§6.8). */
  static final String POWERSHELL_ONLY = " (PowerShell)";

  private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm");

  /** PowerShell also treats the typographic quotes as quote characters. */
  private static final String PS_SINGLE_QUOTES = "'‘’‚‛";

  private static final String PS_DOUBLE_QUOTES = "\"“”„";

  private Login() {}

  /** A missing or invalid setting: exit code 2. */
  static final class UsageError extends Exception {
    private static final long serialVersionUID = 1L;

    UsageError(String message) {
      super(message);
    }
  }

  /**
   * The command's environment and how it was chosen (§6.8).
   *
   * @param environment the environment
   * @param byVariable {@code TRADESMART_ENVIRONMENT} decided it (no {@code --sandbox})
   * @param variableSet {@code TRADESMART_ENVIRONMENT} is set (not blank), with or without {@code
   *     --sandbox}
   */
  record Selection(ApiEnvironment environment, boolean byVariable, boolean variableSet) {
    /** The note saying the variable chose the sandbox; {@code null} otherwise. */
    @Nullable String variableNote() {
      return environment == ApiEnvironment.SANDBOX && byVariable
          ? Environments.VARIABLE_NOTE
          : null;
    }
  }

  /**
   * A command to print, and whether an argument in it is quoted for PowerShell only (Windows, a
   * path holding {@code $}, a backtick, {@code %} or a quote).
   *
   * @param text the command
   * @param powershellOnly whether its quoting works only in PowerShell
   */
  record Printed(String text, boolean powershellOnly) {
    @Override
    public String toString() {
      return text;
    }
  }

  /** Where a key came from: a saved key is not saved again, an environment key never. */
  private enum Source {
    SAVED,
    TYPED,
    ENVIRONMENT
  }

  /** The App Key and Secret key of one login and where each came from (never shown). */
  private record Keys(
      String appKey, String secretKey, Source appKeySource, Source secretKeySource) {
    boolean anySaved() {
      return appKeySource == Source.SAVED || secretKeySource == Source.SAVED;
    }

    @Override
    public String toString() {
      return "Keys[appKey=***, secretKey=***, sources="
          + appKeySource
          + ","
          + secretKeySource
          + "]";
    }
  }

  // ---- the command ---------------------------------------------------------------------------

  /**
   * Runs {@code login}.
   *
   * @param io the surroundings
   * @param args the parsed command line
   * @return the exit code
   * @throws CliIo.Cancelled when the user interrupted
   */
  static int run(CliIo io, Args args, Selection selection) {
    ApiEnvironment environment = selection.environment();
    Environments.Variables names = Environments.variables(environment);
    String login = Environments.loginCommand(environment);
    boolean sandbox = environment == ApiEnvironment.SANDBOX;
    if (sandbox) {
      io.out().println(SANDBOX_FIRST_LINE);
      String note = selection.variableNote();
      if (note != null) {
        io.out().println(note);
      }
    }
    Path path;
    try {
      path = tokenFile(io, args.tokenFile(), environment);
    } catch (UsageError e) {
      io.err().println(e.getMessage());
      return Cli.EXIT_USAGE;
    }
    // Never replace the other environment's login (§6.8): checked before any prompt or request.
    String refusal =
        TokenFile.refuseSave(
            path, environment, pathArg(path, io.platform()), selection.variableSet());
    if (refusal != null) {
      io.err().println(refusal);
      return Cli.EXIT_USAGE;
    }
    Path keysPath = KeyFile.pathFor(path, environment);
    Printed forget = forgetCommand(io, path, environment);
    String problem = otherEnvironmentKeys(keysPath, environment);
    if (problem != null) {
      io.err().println("Cannot use the saved keys: " + problem);
      return Cli.EXIT_USAGE;
    }
    // A newcomer may have no account yet; a returning user (a saved token or keys) is not told.
    boolean firstLogin = !Files.exists(path) && !Files.exists(keysPath);
    String clientId;
    Keys keys;
    try {
      clientId = clientId(io, args.clientId(), firstLogin, environment);
      keys = resolveKeys(io, clientId, keysPath, args.appKey(), forget, environment);
    } catch (UsageError e) {
      io.err().println(e.getMessage());
      return Cli.EXIT_USAGE;
    }
    if (keys.anySaved()) {
      io.out()
          .println(
              "Using the " + savedWhat(keys) + " saved for " + clientId + " in " + keysPath + ".");
    }
    AccessToken token;
    ClientCore.Wiring w = io.wiring();
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            w.transport(),
            io.clock(),
            w.limiterClock(),
            w.sleeper(),
            w.ordersLog(),
            w.transportLog(),
            w.rootLog(),
            w.instrumentsLog(),
            w.timer());
    ClientConfig base = io.config() != null ? io.config() : ClientConfig.defaults();
    // The sandbox's login page and REST host.
    ClientConfig config = base.toBuilder().apiEnvironment(environment).build();
    try (ClientCore client =
        new ClientCore(
            clientId, null, keys.appKey(), keys.secretKey(), config, null, false, wiring)) {
      String code = receiveCode(io, URI.create(client.loginUrl()), args, login);
      if (code == null) {
        io.err().println("No authorisation code received; run `" + login + "` again.");
        savedKeysHint(io, keys, clientId, keysPath, forget);
        return Cli.EXIT_FAILED;
      }
      try {
        // Never retried: the code is single-use.
        token = client.generateSession(code);
      } catch (CancellationException e) {
        throw new CliIo.Cancelled();
      } catch (TradeSmartException e) { // SDK messages never contain secrets
        io.err().println("Login failed: " + ServerText.clean(String.valueOf(e.getMessage())));
        savedKeysHint(io, keys, clientId, keysPath, forget);
        return Cli.EXIT_FAILED;
      }
    }
    // TradeSmart defines no OAuth state: any local process or page can deliver a code to the
    // callback, so only keep a token issued to the account the user asked for.
    for (String account : new String[] {token.userId(), token.accountId()}) {
      if (account != null && !account.isEmpty() && !fold(account).equals(fold(clientId))) {
        io.err()
            .println(
                "This login belongs to account "
                    + ServerText.clean(account, ServerText.VALUE_LIMIT)
                    + ", not "
                    + clientId
                    + " - nothing was saved.");
        return Cli.EXIT_FAILED;
      }
    }
    clientId = firstNonEmpty(token.userId(), token.accountId(), clientId); // the server's spelling
    StoredLogin stored =
        new StoredLogin(
            clientId,
            token.accessToken(),
            token.issuedAt().atZoneSameInstant(Expiry.IST).toOffsetDateTime(),
            token.expiresAt().atZoneSameInstant(Expiry.IST).toOffsetDateTime());
    // Ctrl-C waits for the write (its temp file holds the token): see Main.CancelHook.
    io.saveLock().lock();
    try {
      TokenFile.write(path, stored, environment);
    } catch (IOException e) {
      io.err()
          .println(
              "Logged in, but the token could not be saved to "
                  + path
                  + " ("
                  + reason(e)
                  + "). Choose another file with --token-file PATH and run `"
                  + login
                  + "` again (the login code is single-use).");
      return Cli.EXIT_FAILED;
    } finally {
      io.saveLock().unlock();
    }
    String user = token.uname() != null && !token.uname().isEmpty() ? token.uname() : clientId;
    io.out()
        .println(
            (sandbox ? "Logged in to the SANDBOX as " : "Logged in as ")
                + ServerText.clean(user, ServerText.VALUE_LIMIT)
                + " ("
                + ServerText.clean(
                    firstNonEmpty(token.userId(), null, clientId), ServerText.VALUE_LIMIT)
                + ").");
    io.out()
        .println(
            "The token is valid until "
                + token.expiresAt().atZoneSameInstant(Expiry.IST).format(EXPIRY)
                + " IST (TradeSmart tokens expire daily at 06:00 IST).");
    String logout = sandbox ? Cli.PROG + " logout --sandbox" : Cli.PROG + " logout";
    // In the sandbox, say what makes fromEnv() use the sandbox login (§6.6).
    String when = sandbox ? " " + SANDBOX_FROM_ENV_WHEN : "";
    String note = "";
    if (path.equals(defaultTokenFile(io, environment))) {
      io.out().println("Saved to " + path + "; TradeSmart.fromEnv() uses it" + when + ".");
    } else {
      io.out()
          .println(
              "Saved to "
                  + path
                  + ". For TradeSmart.fromEnv() to use this file"
                  + when
                  + ", set "
                  + names.tokenFile()
                  + " in the environment of your scripts:");
      for (String line : envHints(path.toString(), io.platform(), names.tokenFile())) {
        io.out().println("  " + line);
      }
      logout += " --token-file " + commandArg(path.toString(), io.platform());
      note = powershellOnly(path.toString(), io.platform()) ? POWERSHELL_ONLY : "";
    }
    io.out().println("Remove the saved login with `" + logout + "`" + note + ".");
    if (!args.noSaveKeys()) {
      rememberKeys(io, keys, clientId, keysPath, forget);
    }
    return Cli.EXIT_OK;
  }

  // ---- the code ------------------------------------------------------------------------------

  private static @Nullable String pasteCode(CliIo io) {
    io.out()
        .println(
            "Paste the `code` from the address bar after logging in (or the whole URL) and press"
                + " Enter.");
    String pasted = io.prompt("code or URL: ", true);
    return pasted == null ? null : CallbackServer.extractCode(pasted);
  }

  /** The authorisation code: browser and local callback first, then a pasted code or URL. */
  private static @Nullable String receiveCode(CliIo io, URI url, Args args, String login) {
    int port = args.port();
    String host = args.listenHost();
    if (args.noBrowser()) {
      io.out().println("Open this URL in a browser and log in:");
      io.out().println(url);
      return pasteCode(io);
    }
    if (!Args.isLoopback(host)) {
      io.err()
          .println(
              "Warning: listening on "
                  + host
                  + ":"
                  + port
                  + ". Anyone who can reach that address can deliver a login code; use"
                  + " --listen-host only inside a container whose port is published to 127.0.0.1"
                  + " (for example -p 127.0.0.1:"
                  + port
                  + ":"
                  + port
                  + "). The account check still refuses a token issued to another account.");
    }
    CallbackServer server = null;
    boolean busy = false;
    try {
      server = io.callbackServers().start(ipv4(host), port);
      server.onNotice(line -> io.err().println(line));
    } catch (IOException e) {
      // A bind failure alone is not "busy" (a listen address the machine does not own, a port
      // that needs a privilege): only a program actually answering there is. The error's message
      // is never matched (it is localised on Windows).
      if (e instanceof BindException && listening(host, port)) {
        busy = true;
        // The redirect would reach that program (with the code): no browser is opened for it.
        io.err()
            .println(
                "Cannot use port "
                    + port
                    + ": another program is listening on "
                    + host
                    + ":"
                    + port
                    + ", so the redirect after the login would reach it. The browser is not opened."
                    + " Stop that program and run `"
                    + login
                    + "` again, or open the URL below, log in and paste the code from the"
                    + " address bar.");
      } else {
        io.err()
            .println(
                "Cannot listen on "
                    + host
                    + ":"
                    + port
                    + " ("
                    + reason(e)
                    + "); paste the code instead.");
      }
    }
    try {
      if (!busy && io.openBrowser(url)) {
        io.out().println("Your browser shows the TradeSmart login page; log in there.");
      } else if (server != null) {
        io.out()
            .println(
                "Open this URL in your browser and log in; this window continues by itself after"
                    + " the redirect.");
        io.out().println(url);
      } else {
        io.out().println("Open this URL in a browser and log in:");
        io.out().println(url);
      }
      if (server != null) {
        io.out()
            .println(
                "Waiting up to "
                    + Math.round(io.callbackTimeout().toMillis() / 1000.0)
                    + " s for the redirect to http://"
                    + Args.LOOPBACK
                    + ":"
                    + port
                    + CallbackServer.PATH
                    + " ...");
        String code;
        try {
          code = server.awaitCode(io.callbackTimeout());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new CliIo.Cancelled();
        }
        if (code != null) {
          return code;
        }
        io.err()
            .println(
                "No redirect received in time. If no browser opened, run `"
                    + login
                    + " --no-browser`.");
      }
    } finally {
      if (server != null) {
        server.close();
      }
    }
    return pasteCode(io);
  }

  /**
   * Whether a program accepts a TCP connection at {@code host:port} (a wildcard listen address is
   * probed on loopback). A short connect probe: it sends nothing.
   */
  private static boolean listening(String host, int port) {
    String target = "0.0.0.0".equals(host) ? Args.LOOPBACK : host;
    try (Socket probe = new Socket()) {
      probe.connect(new InetSocketAddress(target, port), 300);
      return true;
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** An IPv4 literal as an address, never looked up (the literal was checked by {@link Args}). */
  private static InetAddress ipv4(String literal) throws UnknownHostException {
    String[] parts = literal.split("\\.", -1);
    byte[] bytes = new byte[4];
    for (int i = 0; i < 4; i++) {
      bytes[i] = (byte) Integer.parseInt(parts[i]);
    }
    return InetAddress.getByAddress(literal, bytes);
  }

  // ---- settings and keys ---------------------------------------------------------------------

  /** An environment value; only an empty one counts as unset (as the Python command reads it). */
  private static @Nullable String envValue(CliIo io, String name) {
    String value = io.env().apply(name);
    return value == null || value.isEmpty() ? null : value;
  }

  private static String clientId(
      CliIo io, @Nullable String option, boolean firstLogin, ApiEnvironment environment)
      throws UsageError {
    String variable = Environments.variables(environment).clientId();
    String value = option != null ? option : envValue(io, variable);
    if (value == null) {
      nameIgnoredProductionVariable(io, environment, Environments.Variables::clientId);
      if (firstLogin) {
        // A newcomer may have no account yet; in the sandbox, no access yet.
        io.out()
            .println(
                environment == ApiEnvironment.SANDBOX
                    ? SANDBOX_ACCESS_HINT
                    : "No TradeSmart account yet? Open one at " + SignupLink.url("cli"));
      }
      value = io.prompt(prompt(environment, "client id"), true);
      if (value == null) {
        throw new UsageError("No client id given: pass --client-id or set " + variable + ".");
      }
    }
    value = Whitespace.strip(value);
    if (value.isEmpty()) {
      throw new UsageError("The client id must not be empty.");
    }
    return value;
  }

  /**
   * App Key and Secret key from, in order: the option / environment, the saved entry, a prompt. The
   * saved-keys file is read only when a key is still missing; an unusable file is a usage error
   * (its content is never shown).
   */
  private static Keys resolveKeys(
      CliIo io,
      String clientId,
      Path keysPath,
      @Nullable String appKeyOption,
      Printed forget,
      ApiEnvironment environment)
      throws UsageError {
    Environments.Variables names = Environments.variables(environment);
    String appKeyEnv = names.appKey();
    String secretKeyEnv = names.secretKey();
    String appKey = appKeyOption;
    Source appSource = appKeyOption != null ? Source.TYPED : null;
    if (appKey == null) {
      appKey = envValue(io, appKeyEnv);
      appSource = appKey != null ? Source.ENVIRONMENT : null;
    }
    String secretKey = envValue(io, secretKeyEnv);
    Source secretSource = secretKey != null ? Source.ENVIRONMENT : null;
    if (appKey == null || secretKey == null) {
      SavedKeys saved;
      try {
        saved = KeyFile.read(keysPath, clientId).orElse(null);
      } catch (KeyFileException e) {
        throw new UsageError(
            "Cannot log in with saved keys: "
                + e.getMessage()
                + ". Remove that file with "
                + backticked(forget, null, io.platform())
                + " (it removes every saved key there and the saved login), or set "
                + appKeyEnv
                + " and "
                + secretKeyEnv
                + ".");
      }
      if (saved != null) {
        if (appKey == null && saved.appKey() != null) {
          appKey = saved.appKey();
          appSource = Source.SAVED;
        }
        if (secretKey == null && saved.secretKey() != null) {
          secretKey = saved.secretKey().reveal();
          secretSource = Source.SAVED;
        }
      }
    }
    if (appKey == null) {
      nameIgnoredProductionVariable(io, environment, Environments.Variables::appKey);
      appKey = io.prompt(prompt(environment, "app key"), false);
      if (appKey == null) {
        throw new UsageError("No app key given: pass --app-key or set " + appKeyEnv + ".");
      }
      appSource = Source.TYPED;
    }
    if (secretKey == null) {
      nameIgnoredProductionVariable(io, environment, Environments.Variables::secretKey);
      secretKey = io.prompt(prompt(environment, "secret key"), false);
      if (secretKey == null) {
        throw new UsageError("No secret key given: set " + secretKeyEnv + ".");
      }
      secretSource = Source.TYPED;
    }
    appKey = Whitespace.strip(appKey);
    secretKey = Whitespace.strip(secretKey);
    if (appKey.isEmpty()) {
      throw new UsageError("The app key must not be empty.");
    }
    if (secretKey.isEmpty()) {
      throw new UsageError("The secret key must not be empty.");
    }
    return new Keys(appKey, secretKey, sourceOf(appSource), sourceOf(secretSource));
  }

  /** {@code Client id: }, or {@code Sandbox client id: } in the sandbox (§6.6). */
  private static String prompt(ApiEnvironment environment, String label) {
    String text = environment == ApiEnvironment.SANDBOX ? "sandbox " + label : label;
    return Character.toUpperCase(text.charAt(0)) + text.substring(1) + ": ";
  }

  /**
   * In a sandbox login, on stderr, right before a value is asked for: its production variable when
   * that is set (not blank), since the sandbox never reads it (§6.6). Presence only; the value is
   * never kept or shown.
   */
  private static void nameIgnoredProductionVariable(
      CliIo io, ApiEnvironment environment, Function<Environments.Variables, String> which) {
    if (environment != ApiEnvironment.SANDBOX) {
      return;
    }
    String ignored = which.apply(Environments.variables(ApiEnvironment.PRODUCTION));
    String value = io.env().apply(ignored);
    if (value != null && !Whitespace.isBlank(value)) {
      io.err()
          .println(
              ignored
                  + " is ignored in the sandbox; set "
                  + which.apply(Environments.variables(ApiEnvironment.SANDBOX)));
    }
  }

  private static Source sourceOf(@Nullable Source source) {
    if (source == null) {
      throw new IllegalStateException("a key without a source");
    }
    return source;
  }

  private static String savedWhat(Keys keys) {
    List<String> names = new ArrayList<>();
    if (keys.appKeySource() == Source.SAVED) {
      names.add("App Key");
    }
    if (keys.secretKeySource() == Source.SAVED) {
      names.add("Secret key");
    }
    return String.join(" and ", names);
  }

  /** After a failed login: the saved keys may be wrong; say how to forget them (no loop). */
  private static void savedKeysHint(
      CliIo io, Keys keys, String clientId, Path keysPath, Printed forget) {
    if (!keys.anySaved()) {
      return;
    }
    io.err()
        .println(
            "The keys saved for "
                + clientId
                + " in "
                + keysPath
                + " were used. If they are wrong or were changed on the API Dashboard, forget them"
                + " with "
                + backticked(forget, clientId, io.platform())
                + " and log in again.");
  }

  /** Saves the typed keys (never ones from the environment) after a successful login. */
  private static void rememberKeys(
      CliIo io, Keys keys, String clientId, Path keysPath, Printed forget) {
    String appKey = keys.appKeySource() == Source.TYPED ? keys.appKey() : null;
    String secretKey = keys.secretKeySource() == Source.TYPED ? keys.secretKey() : null;
    if (appKey == null && secretKey == null) {
      return;
    }
    io.saveLock().lock(); // the temp file holds the keys: Ctrl-C waits for the write
    try {
      KeyFile.save(keysPath, clientId, appKey, secretKey);
    } catch (KeyFileException e) { // its message names the file
      io.err()
          .println(
              "The keys could not be saved: "
                  + e.getMessage()
                  + "; the next login asks for them again.");
      return;
    } catch (IOException e) {
      io.err()
          .println(
              "The keys could not be saved to "
                  + keysPath
                  + " ("
                  + reason(e)
                  + "); the next login asks for them again.");
      return;
    } finally {
      io.saveLock().unlock();
    }
    List<String> what = new ArrayList<>();
    if (appKey != null) {
      what.add("App Key");
    }
    if (secretKey != null) {
      what.add("Secret key");
    }
    io.out()
        .println(
            "Saved the "
                + String.join(" and ", what)
                + " for "
                + clientId
                + " to "
                + keysPath
                + " (readable only by you, not encrypted); the next login uses them.");
    io.out().println("Forget them with " + backticked(forget, clientId, io.platform()) + ".");
  }

  // ---- paths ---------------------------------------------------------------------------------

  /**
   * The token file in use: {@code --token-file} ({@code ~} expanded, made absolute, a link kept as
   * given), else {@code TRADESMART_TOKEN_FILE}, else the per-user default.
   *
   * @throws UsageError when the path is not valid or the home folder is unknown
   */
  static Path tokenFile(CliIo io, @Nullable String option, ApiEnvironment environment)
      throws UsageError {
    String variable = Environments.variables(environment).tokenFile();
    try {
      if (option == null || option.isEmpty()) {
        return TokenFile.resolvePath(io.env(), io.platform(), io.cwd(), environment);
      }
      String text = io.platform() == Platform.WINDOWS ? option.replace('\\', '/') : option;
      io.cwd().getFileSystem().getPath(text); // refuse an invalid path with this option's name
      return TokenFile.resolvePath(
          name -> name.equals(variable) ? option : io.env().apply(name),
          io.platform(),
          io.cwd(),
          environment);
    } catch (InvalidPathException e) {
      throw new UsageError("--token-file is not a valid path; give the token file's path");
    } catch (ConfigurationException e) {
      throw new UsageError(String.valueOf(e.getMessage()));
    }
  }

  /** The file {@code TradeSmart.fromEnv()} reads, or {@code null} when it cannot be found. */
  private static @Nullable Path defaultTokenFile(CliIo io, ApiEnvironment environment) {
    try {
      return TokenFile.resolvePath(io.env(), io.platform(), io.cwd(), environment);
    } catch (ConfigurationException e) {
      return null;
    }
  }

  /** {@code <prog> logout --forget-keys}, naming {@code path} when it is not the default file. */
  static Printed forgetCommand(CliIo io, Path path, ApiEnvironment environment) {
    String command =
        environment == ApiEnvironment.SANDBOX
            ? Cli.PROG + " logout --sandbox"
            : Cli.PROG + " logout";
    boolean powershellOnly = false;
    if (!path.equals(defaultTokenFile(io, environment))) {
      command += " --token-file " + commandArg(path.toString(), io.platform());
      powershellOnly = powershellOnly(path.toString(), io.platform());
    }
    return new Printed(command + " --forget-keys", powershellOnly);
  }

  /**
   * {@code `command [--client-id ID]`}, followed by {@code (PowerShell)} when an argument in it is
   * quoted for PowerShell only.
   */
  static String backticked(Printed command, @Nullable String clientId, Platform platform) {
    String text = command.text();
    boolean powershellOnly = command.powershellOnly();
    if (clientId != null) {
      String arg = quotedArg(clientId, platform);
      text += " --client-id " + arg;
      powershellOnly |= !arg.equals(clientId) && powershellOnly(clientId, platform);
    }
    return "`" + text + "`" + (powershellOnly ? POWERSHELL_ONLY : "");
  }

  /**
   * {@code path} as the last argument of a printed command, followed by {@code (PowerShell)} when
   * its quoting works only in PowerShell (the refusals of §6.8).
   *
   * @param path the path
   * @param platform the platform
   * @return the argument, maybe marked
   */
  static String pathArg(Path path, Platform platform) {
    String text = path.toString();
    return commandArg(text, platform) + (powershellOnly(text, platform) ? POWERSHELL_ONLY : "");
  }

  /**
   * Why the keys file is refused: a link (links followed) to another environment's keys file {@code
   * <env>-credentials.json}, which this command must never read or rewrite; else {@code null}.
   */
  static @Nullable String otherEnvironmentKeys(Path keysPath, ApiEnvironment environment) {
    Path real = realPath(keysPath);
    Path fileName = real.getFileName();
    String name = fileName == null ? "" : fileName.toString();
    String folded = fold(name);
    if (!folded.equals(KeyFile.fileName(environment))
        && (folded.equals(KeyFile.FILE_NAME) || folded.endsWith("-" + KeyFile.FILE_NAME))) {
      return keysPath
          + " is a link to another environment's saved keys ("
          + name
          + "); remove the link (each environment keeps its own keys).";
    }
    return null;
  }

  /** Links followed as far as they go, also to a target that does not exist (yet). */
  private static Path realPath(Path path) {
    Path current = path.toAbsolutePath();
    for (int hops = 0; hops < 40; hops++) {
      try {
        return current.toRealPath();
      } catch (IOException | SecurityException e) {
        if (!Files.isSymbolicLink(current)) {
          return current;
        }
        try {
          current = current.resolveSibling(Files.readSymbolicLink(current)).normalize();
        } catch (IOException | RuntimeException again) {
          return current;
        }
      }
    }
    return current;
  }

  // ---- text ----------------------------------------------------------------------------------

  /** Close to Python's {@code str.casefold()}. */
  static String fold(String text) {
    return text.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
  }

  private static String firstNonEmpty(@Nullable String a, @Nullable String b, String fallback) {
    if (a != null && !a.isEmpty()) {
      return a;
    }
    if (b != null && !b.isEmpty()) {
      return b;
    }
    return fallback;
  }

  /**
   * An operating-system error in words, never the exception's message (it can carry a path).
   *
   * @param error the error
   * @return the reason
   */
  static String reason(IOException error) {
    if (error instanceof CallbackServer.LoggerNotSilencedException) {
      return CallbackServer.LoggerNotSilencedException.MESSAGE; // a fixed text, no values in it
    }
    if (error instanceof AccessDeniedException) {
      return "permission denied";
    }
    if (error instanceof NoSuchFileException) {
      return "no such file or directory";
    }
    if (error instanceof FileAlreadyExistsException) {
      return "file exists";
    }
    if (error instanceof DirectoryNotEmptyException) {
      return "directory not empty";
    }
    if (error instanceof NotDirectoryException) {
      return "not a directory";
    }
    if (error instanceof FileSystemException fs && fs.getReason() != null) {
      return fs.getReason();
    }
    if (error instanceof java.net.SocketException && error.getMessage() != null) {
      return error.getMessage(); // "Address already in use" and the like: no values in it
    }
    return error.getClass().getSimpleName();
  }

  private static String posixQuote(String text) {
    return "'" + text.replace("'", "'\\''") + "'";
  }

  private static String powershellQuote(String text) {
    String quoted = text;
    for (int i = 0; i < PS_SINGLE_QUOTES.length(); i++) {
      String quote = String.valueOf(PS_SINGLE_QUOTES.charAt(i));
      quoted = quoted.replace(quote, quote + quote);
    }
    return "'" + quoted + "'";
  }

  /** Whether {@code text} survives double quotes in cmd.exe ({@code %} always expands there). */
  private static boolean cmdSafe(String text) {
    return !text.contains("%") && !text.contains("\"");
  }

  /**
   * The commands setting {@code TRADESMART_TOKEN_FILE} for each shell of {@code platform}.
   *
   * @param path the token file
   * @param platform the platform
   * @return one line per shell
   */
  public static List<String> envHints(String path, Platform platform) {
    return envHints(path, platform, ENV_VAR);
  }

  /**
   * As {@link #envHints(String, Platform)} for the variable {@code variable} (the sandbox's token
   * file variable, say).
   *
   * @param path the token file
   * @param platform the platform
   * @param variable the variable to set
   * @return one line per shell
   */
  public static List<String> envHints(String path, Platform platform, String variable) {
    if (platform != Platform.WINDOWS) {
      return List.of("export " + variable + "=" + posixQuote(path));
    }
    String cmd =
        cmdSafe(path)
            ? "set \"" + variable + "=" + path + "\""
            : "(this path cannot be quoted safely for cmd; use PowerShell)";
    return List.of(
        "PowerShell: $env:" + variable + " = " + powershellQuote(path), "cmd:        " + cmd);
  }

  /**
   * Whether {@code path} can be quoted for PowerShell only (Windows; it holds a character cmd or
   * PowerShell expands inside double quotes, or a quote).
   *
   * @param path the path
   * @param platform the platform
   * @return whether {@link #commandArg} is PowerShell-only
   */
  public static boolean powershellOnly(String path, Platform platform) {
    if (platform != Platform.WINDOWS) {
      return false;
    }
    boolean expands = false;
    String expanding = "$`" + PS_DOUBLE_QUOTES;
    for (int i = 0; i < expanding.length(); i++) {
      expands |= path.indexOf(expanding.charAt(i)) >= 0;
    }
    return !cmdSafe(path) || expands;
  }

  /**
   * {@code path} quoted as one command-line argument for {@code platform}.
   *
   * @param path the path
   * @param platform the platform
   * @return the quoted argument
   */
  public static String commandArg(String path, Platform platform) {
    if (platform != Platform.WINDOWS) {
      return posixQuote(path);
    }
    return powershellOnly(path, platform) ? powershellQuote(path) : "\"" + path + "\"";
  }

  /**
   * {@code text} as one command-line argument: as is when plain (ASCII letters, digits, {@code
   * -_.}), else quoted for {@code platform}.
   *
   * @param text the text
   * @param platform the platform
   * @return the argument
   */
  public static String quotedArg(String text, Platform platform) {
    boolean plain = !text.isEmpty();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      plain &=
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '-'
              || c == '_'
              || c == '.';
    }
    return plain ? text : commandArg(text, platform);
  }
}
