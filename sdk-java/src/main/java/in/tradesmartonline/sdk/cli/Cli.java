package in.tradesmartonline.sdk.cli;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.KeyFileException;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The login command {@code java -jar tradesmart-<version>.jar [login|token-path|logout]}
 * (sdk-behaviour.md §6.6-6.7): log in once a day and save the token for {@code
 * TradeSmart.fromEnv()}, shared with the Python and JavaScript login commands. It never prints the
 * access token, the secret key, the checksum or the login code.
 *
 * <p>Exit codes: {@value #EXIT_OK} success, {@value #EXIT_FAILED} login failed or cancelled,
 * {@value #EXIT_USAGE} usage or configuration error.
 */
public final class Cli {

  /** How the command is run. */
  public static final String PROG = "java -jar tradesmart-" + Version.VERSION + ".jar";

  /** Success. */
  public static final int EXIT_OK = 0;

  /** The login failed or was cancelled. */
  public static final int EXIT_FAILED = 1;

  /** A usage or configuration error. */
  public static final int EXIT_USAGE = 2;

  private Cli() {}

  /**
   * Runs the command line.
   *
   * @param argv the arguments after the program name
   * @param io the surroundings
   * @return the exit code
   */
  public static int run(List<String> argv, CliIo io) {
    Args args;
    try {
      args = Args.parse(argv);
    } catch (Args.UsageException e) {
      io.err().println(PROG + ": error: " + e.getMessage());
      io.err().println("Run `" + PROG + " --help` for the options.");
      return EXIT_USAGE;
    }
    if (args.command().equals(Args.HELP)) {
      io.out().println(Args.helpText());
      return EXIT_OK;
    }
    Login.Selection selection; // every command, before anything is read, sent or removed
    try {
      selection = environment(io, args);
    } catch (Login.UsageError e) {
      io.err().println(e.getMessage());
      return EXIT_USAGE;
    }
    try {
      return switch (args.command()) {
        case "token-path" -> tokenPath(io, args, selection);
        case "logout" -> logout(io, args, selection);
        default -> Login.run(io, args, selection);
      };
    } catch (CliIo.Cancelled e) {
      io.err().println("Cancelled.");
      return EXIT_FAILED;
    } catch (VirtualMachineError e) {
      throw e; // out of memory, a stack overflow: nothing sensible is left to do here
    } catch (RuntimeException | Error e) {
      // Only the type: a message or a stack could carry a value.
      io.err().println("Unexpected error: " + e.getClass().getSimpleName());
      return EXIT_FAILED;
    }
  }

  /**
   * The command's environment: {@code --sandbox}, else {@code TRADESMART_ENVIRONMENT}, else
   * production (§6.8), and how it was chosen. A bad variable, or {@code --sandbox} with {@code
   * TRADESMART_ENVIRONMENT=production}, is a usage error.
   */
  private static Login.Selection environment(CliIo io, Args args) throws Login.UsageError {
    ApiEnvironment variable;
    try {
      variable = Environments.selectedByVariable(io.env());
    } catch (ConfigurationException e) {
      throw new Login.UsageError(String.valueOf(e.getMessage()));
    }
    boolean variableSet = variable != null; // set and not blank (blank is unset)
    if (args.sandbox()) {
      if (variable == ApiEnvironment.PRODUCTION) {
        throw new Login.UsageError(
            "--sandbox conflicts with " + Environments.VARIABLE + "=production; remove one");
      }
      return new Login.Selection(ApiEnvironment.SANDBOX, false, variableSet);
    }
    return variable != null
        ? new Login.Selection(variable, true, true)
        : new Login.Selection(ApiEnvironment.PRODUCTION, false, false);
  }

  private static int tokenPath(CliIo io, Args args, Login.Selection selection) {
    String note = selection.variableNote();
    if (note != null) {
      io.err().println(note); // stdout stays the bare path
    }
    try {
      io.out().println(Login.tokenFile(io, args.tokenFile(), selection.environment()));
      return EXIT_OK;
    } catch (Login.UsageError e) {
      io.err().println(e.getMessage());
      return EXIT_USAGE;
    }
  }

  // ---- logout --------------------------------------------------------------------------------

  private static int logout(CliIo io, Args args, Login.Selection selection) {
    ApiEnvironment environment = selection.environment();
    String note = selection.variableNote();
    if (note != null) {
      io.err().println(note);
    }
    Path path;
    try {
      path = Login.tokenFile(io, args.tokenFile(), environment);
    } catch (Login.UsageError e) {
      io.err().println(e.getMessage());
      return EXIT_USAGE;
    }
    // Never remove the other environment's login (§6.8); nothing is removed, keys included.
    String refusal =
        TokenFile.refuseLogout(
            path, environment, Login.pathArg(path, io.platform()), selection.variableSet());
    if (refusal != null) {
      io.err().println(refusal);
      return EXIT_FAILED;
    }
    int status = removeLogin(io, path);
    if (args.forgetKeys()) {
      Path keysPath = KeyFile.pathFor(path, environment);
      String given = args.clientId();
      String clientId = given == null ? null : Whitespace.strip(given); // blank: refused by Args
      String problem = clientId == null ? null : Login.otherEnvironmentKeys(keysPath, environment);
      if (problem != null) {
        // Forgetting one id would rewrite that file under this name.
        io.err().println("Cannot forget the keys of " + clientId + ": " + problem);
        return EXIT_FAILED;
      }
      int forgot = forgetKeys(io, keysPath, clientId, Login.forgetCommand(io, path, environment));
      status = Math.max(status, forgot);
    }
    return status;
  }

  /** Deletes the token file and says so. */
  private static int removeLogin(CliIo io, Path path) {
    boolean removed;
    try {
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        throw new FileSystemException(path.toString(), null, "is a folder, not a file");
      }
      removed = Files.deleteIfExists(path);
    } catch (IOException e) {
      io.err()
          .println("Could not remove the saved login at " + path + " (" + Login.reason(e) + ").");
      return EXIT_FAILED;
    }
    io.out()
        .println(
            removed
                ? "Removed the saved login at " + path + "."
                : "No saved login at " + path + ".");
    return EXIT_OK;
  }

  /** Removes the saved keys of {@code clientId}, or the whole file when {@code null}. */
  private static int forgetKeys(
      CliIo io, Path keysPath, @Nullable String clientId, Login.Printed forgetCommand) {
    if (clientId != null) {
      boolean forgotten;
      io.saveLock().lock(); // a rewrite's temp file holds the other keys: Ctrl-C waits for it
      try {
        forgotten = KeyFile.forget(keysPath, clientId);
      } catch (KeyFileException e) {
        io.err()
            .println(
                "Cannot forget the keys of "
                    + clientId
                    + ": "
                    + e.getMessage()
                    + ". Run "
                    + Login.backticked(forgetCommand, null, io.platform())
                    + " (without --client-id) to remove the whole file.");
        return EXIT_FAILED;
      } catch (IOException e) {
        io.err()
            .println(
                "Could not update the saved keys at " + keysPath + " (" + Login.reason(e) + ").");
        return EXIT_FAILED;
      } finally {
        io.saveLock().unlock();
      }
      io.out()
          .println(
              forgotten
                  ? "Forgot the saved keys for " + clientId + " in " + keysPath + "."
                  : "No saved keys for " + clientId + " in " + keysPath + ".");
      return EXIT_OK;
    }
    @Nullable List<String> ids;
    try {
      ids = KeyFile.clientIds(keysPath);
    } catch (KeyFileException e) {
      ids = null; // unusable: removed below without reading or showing it
    }
    boolean removed;
    try {
      removed = KeyFile.delete(keysPath);
    } catch (IOException e) {
      io.err()
          .println(
              "Could not remove the saved keys at " + keysPath + " (" + Login.reason(e) + ").");
      return EXIT_FAILED;
    }
    if (!removed) {
      io.out().println("No saved keys at " + keysPath + ".");
    } else if (ids == null) {
      io.out().println("Removed the unreadable saved keys file " + keysPath + ".");
    } else {
      io.out()
          .println(
              "Forgot the saved keys of every client id ("
                  + String.join(", ", ids)
                  + "): removed "
                  + keysPath
                  + ".");
    }
    return EXIT_OK;
  }
}
