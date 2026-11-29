package in.tradesmartonline.sdk.cli;

import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.KeyFileException;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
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
    try {
      return switch (args.command()) {
        case Args.HELP -> {
          io.out().println(Args.helpText());
          yield EXIT_OK;
        }
        case "token-path" -> tokenPath(io, args);
        case "logout" -> logout(io, args);
        default -> Login.run(io, args);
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

  private static int tokenPath(CliIo io, Args args) {
    try {
      io.out().println(Login.tokenFile(io, args.tokenFile()));
      return EXIT_OK;
    } catch (Login.UsageError e) {
      io.err().println(e.getMessage());
      return EXIT_USAGE;
    }
  }

  // ---- logout --------------------------------------------------------------------------------

  private static int logout(CliIo io, Args args) {
    Path path;
    try {
      path = Login.tokenFile(io, args.tokenFile());
    } catch (Login.UsageError e) {
      io.err().println(e.getMessage());
      return EXIT_USAGE;
    }
    int status = removeLogin(io, path);
    if (args.forgetKeys()) {
      Path keysPath = KeyFile.pathFor(path);
      String given = args.clientId();
      String clientId = given == null ? null : Whitespace.strip(given); // blank: refused by Args
      String problem = clientId == null ? null : Login.otherEnvironmentKeys(keysPath);
      if (problem != null) {
        // Forgetting one id would rewrite that file under this name.
        io.err().println("Cannot forget the keys of " + clientId + ": " + problem);
        return EXIT_FAILED;
      }
      int forgot = forgetKeys(io, keysPath, clientId, Login.forgetCommand(io, path));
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
      CliIo io, Path keysPath, @Nullable String clientId, String forgetCommand) {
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
                    + ". Run `"
                    + forgetCommand
                    + "` (without --client-id) to remove the whole file.");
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
