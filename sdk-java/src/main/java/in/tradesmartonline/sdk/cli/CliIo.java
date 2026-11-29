package in.tradesmartonline.sdk.cli;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Everything the login command takes from its surroundings, injected so that tests never touch the
 * real process, terminal, browser or network: the environment, the output streams, the prompts, the
 * browser, the clock, the platform's file rules, the current folder, the client wiring (its
 * transport) and the callback server. {@link Main} wires the real ones.
 */
public final class CliIo {

  /** Asks the user one question. */
  @FunctionalInterface
  public interface Prompter {
    /**
     * Asks {@code question} and reads one line.
     *
     * @param question the prompt, shown without a newline
     * @param echo {@code false} for a secret: what is typed is not shown (when the input is a
     *     terminal)
     * @return the line, or {@code null} when the input has ended
     * @throws Cancelled when the user interrupted the prompt
     */
    @Nullable String prompt(String question, boolean echo);
  }

  /** The user interrupted the command (Ctrl-C at a prompt or while waiting): exit code 1. */
  public static final class Cancelled extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Creates the exception. */
    public Cancelled() {
      super("Cancelled.");
    }
  }

  /** How long the callback server waits for the redirect by default. */
  public static final Duration DEFAULT_CALLBACK_TIMEOUT = Duration.ofMinutes(2);

  private final Function<String, @Nullable String> env;
  private final PrintStream out;
  private final PrintStream err;
  private final Prompter prompter;
  private final Predicate<URI> browser;
  private final Clock clock;
  private final Platform platform;
  private final Path cwd;
  private final ClientCore.Wiring wiring;
  private final @Nullable ClientConfig config;
  private final CallbackServer.Factory callbackServers;
  private final Duration callbackTimeout;
  private final Lock saveLock;

  private CliIo(Builder b) {
    this.env = Objects.requireNonNull(b.env, "env");
    this.out = Objects.requireNonNull(b.out, "out");
    this.err = Objects.requireNonNull(b.err, "err");
    this.prompter = Objects.requireNonNull(b.prompter, "prompter");
    this.browser = Objects.requireNonNull(b.browser, "browser");
    this.clock = b.clock;
    this.platform = b.platform;
    this.cwd = b.cwd != null ? b.cwd : Path.of("").toAbsolutePath();
    this.wiring = b.wiring != null ? b.wiring : ClientCore.Wiring.defaults();
    this.config = b.config;
    this.callbackServers = b.callbackServers;
    this.callbackTimeout = b.callbackTimeout;
    this.saveLock = b.saveLock;
  }

  /**
   * The real process: its environment, {@code System.out} / {@code System.err}, the terminal (or
   * standard input), the system browser and clock.
   *
   * @return the wiring {@link Main} runs with
   */
  public static CliIo system() {
    return builder()
        .env(System::getenv)
        .out(System.out)
        .err(System.err)
        .prompter(linePrompter(System.in, System.out, System.err, terminal()))
        .browser(BrowserOpener::open)
        .build();
  }

  /**
   * A builder; {@code env}, {@code out}, {@code err}, {@code prompter} and {@code browser} must be
   * set, the rest default to the real ones.
   *
   * @return the builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /** {@return the environment as a function} */
  public Function<String, @Nullable String> env() {
    return env;
  }

  /** {@return the normal output} */
  public PrintStream out() {
    return out;
  }

  /** {@return the warning and error output} */
  public PrintStream err() {
    return err;
  }

  /**
   * Asks the user a question.
   *
   * @param question the prompt
   * @param echo {@code false} for a secret
   * @return the answer, or {@code null} when the input has ended
   * @throws Cancelled when the user interrupted the prompt
   */
  public @Nullable String prompt(String question, boolean echo) {
    return prompter.prompt(question, echo);
  }

  /**
   * Opens {@code url} in a browser.
   *
   * @param url the login page
   * @return whether a browser was launched
   */
  public boolean openBrowser(URI url) {
    return browser.test(url);
  }

  /** {@return the clock the token's issue time is read from} */
  public Clock clock() {
    return clock;
  }

  /** {@return whose file locations and shell hints apply} */
  public Platform platform() {
    return platform;
  }

  /** {@return the current folder (relative paths are made absolute against it)} */
  public Path cwd() {
    return cwd;
  }

  /** {@return the client wiring ({@code GenAcsTok} goes through its transport)} */
  public ClientCore.Wiring wiring() {
    return wiring;
  }

  /** {@return the client configuration, or {@code null} for the defaults} */
  public @Nullable ClientConfig config() {
    return config;
  }

  /** {@return how the callback server is started} */
  public CallbackServer.Factory callbackServers() {
    return callbackServers;
  }

  /** {@return how long to wait for the redirect} */
  public Duration callbackTimeout() {
    return callbackTimeout;
  }

  /**
   * {@return the lock held while the token or the keys are written: Ctrl-C lets such a write
   * finish, so no temp file holding a secret is left behind}
   */
  public Lock saveLock() {
    return saveLock;
  }

  // ---- the real prompts ----------------------------------------------------------------------

  /**
   * The terminal, or {@code null} when the input is not one. On Java 22 and newer {@code
   * System.console()} also returns a console for redirected input; its {@code isTerminal()} then
   * tells them apart.
   */
  @SuppressWarnings("SystemConsoleNull") // handled: isTerminal() is asked below on Java 22+
  static @Nullable Console terminal() {
    Console console = System.console();
    if (console == null) {
      return null;
    }
    try {
      Object terminal = Console.class.getMethod("isTerminal").invoke(console);
      return Boolean.TRUE.equals(terminal) ? console : null;
    } catch (NoSuchMethodException e) {
      return console; // before Java 22 a console is always a terminal
    } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
      return null;
    }
  }

  /**
   * Prompts on a terminal ({@code readPassword} for a secret) or, without one, on lines of {@code
   * in}: a secret is then read as a plain line, after one warning that it will be shown.
   *
   * @param in the input when there is no terminal
   * @param out where a question is shown when there is no terminal
   * @param err where the warning goes
   * @param console the terminal, or {@code null}
   * @return the prompter
   */
  public static Prompter linePrompter(
      InputStream in, PrintStream out, PrintStream err, @Nullable Console console) {
    if (console != null) {
      return (question, echo) -> {
        if (echo) {
          return console.readLine("%s", question);
        }
        char[] secret = console.readPassword("%s", question);
        return secret == null ? null : new String(secret);
      };
    }
    BufferedReader reader = new BufferedReader(new InputStreamReader(in, Charset.defaultCharset()));
    boolean[] warned = {false};
    return (question, echo) -> {
      if (!echo && !warned[0]) {
        warned[0] = true;
        err.println("Warning: this input is not a terminal, so what you type is not hidden.");
      }
      out.print(question);
      out.flush();
      try {
        return reader.readLine();
      } catch (InterruptedIOException e) {
        throw new Cancelled();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    };
  }

  /** Builds a {@link CliIo}. */
  public static final class Builder {
    private @Nullable Function<String, @Nullable String> env;
    private @Nullable PrintStream out;
    private @Nullable PrintStream err;
    private @Nullable Prompter prompter;
    private @Nullable Predicate<URI> browser;
    private Clock clock = Clock.systemUTC();
    private Platform platform = Platform.current();
    private @Nullable Path cwd;
    private ClientCore.@Nullable Wiring wiring;
    private @Nullable ClientConfig config;
    private CallbackServer.Factory callbackServers = CallbackServer::start;
    private Duration callbackTimeout = DEFAULT_CALLBACK_TIMEOUT;
    private Lock saveLock = new ReentrantLock();

    private Builder() {}

    /**
     * Sets the environment.
     *
     * @param value returns a variable's value, or {@code null} when unset
     * @return this builder
     */
    public Builder env(Function<String, @Nullable String> value) {
      this.env = value;
      return this;
    }

    /**
     * Sets the normal output.
     *
     * @param value the stream
     * @return this builder
     */
    public Builder out(PrintStream value) {
      this.out = value;
      return this;
    }

    /**
     * Sets the warning and error output.
     *
     * @param value the stream
     * @return this builder
     */
    public Builder err(PrintStream value) {
      this.err = value;
      return this;
    }

    /**
     * Sets how questions are asked.
     *
     * @param value the prompter
     * @return this builder
     */
    public Builder prompter(Prompter value) {
      this.prompter = value;
      return this;
    }

    /**
     * Sets how the login page is opened.
     *
     * @param value returns whether a browser was launched
     * @return this builder
     */
    public Builder browser(Predicate<URI> value) {
      this.browser = value;
      return this;
    }

    /**
     * Sets the clock (default: the system clock).
     *
     * @param value the clock
     * @return this builder
     */
    public Builder clock(Clock value) {
      this.clock = Objects.requireNonNull(value);
      return this;
    }

    /**
     * Sets the platform (default: this JVM's).
     *
     * @param value the platform
     * @return this builder
     */
    public Builder platform(Platform value) {
      this.platform = Objects.requireNonNull(value);
      return this;
    }

    /**
     * Sets the current folder (default: the JVM's).
     *
     * @param value the folder
     * @return this builder
     */
    public Builder cwd(Path value) {
      this.cwd = value;
      return this;
    }

    /**
     * Sets the client wiring (default: the real transport).
     *
     * @param value the wiring
     * @return this builder
     */
    public Builder wiring(ClientCore.Wiring value) {
      this.wiring = value;
      return this;
    }

    /**
     * Sets the client configuration (default: the defaults).
     *
     * @param value the configuration
     * @return this builder
     */
    public Builder config(ClientConfig value) {
      this.config = value;
      return this;
    }

    /**
     * Sets how the callback server is started (default: {@link CallbackServer#start}).
     *
     * @param value the factory
     * @return this builder
     */
    public Builder callbackServers(CallbackServer.Factory value) {
      this.callbackServers = Objects.requireNonNull(value);
      return this;
    }

    /**
     * Sets how long to wait for the redirect (default 120 s).
     *
     * @param value the wait
     * @return this builder
     */
    public Builder callbackTimeout(Duration value) {
      this.callbackTimeout = Objects.requireNonNull(value);
      return this;
    }

    /**
     * Sets the lock held while a file holding the token or the keys is written (default: a new
     * lock); {@link Main}'s Ctrl-C hook waits for it.
     *
     * @param value the lock
     * @return this builder
     */
    public Builder saveLock(Lock value) {
      this.saveLock = Objects.requireNonNull(value);
      return this;
    }

    /**
     * Builds the {@link CliIo}.
     *
     * @return it
     * @throws NullPointerException when {@code env}, {@code out}, {@code err}, {@code prompter} or
     *     {@code browser} is not set
     */
    public CliIo build() {
      return new CliIo(this);
    }
  }
}
