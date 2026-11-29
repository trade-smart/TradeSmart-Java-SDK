package in.tradesmartonline.sdk.cli;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Opens the login page in the user's browser with the system's own launcher ({@code rundll32
 * url.dll,FileProtocolHandler} on Windows, {@code open} on macOS, {@code xdg-open} elsewhere). The
 * program and its arguments are an array handed to {@link ProcessBuilder}, never a shell string,
 * and only {@code http} and {@code https} URLs are opened. It does not need {@code java.desktop}.
 */
public final class BrowserOpener {

  /** How long a launcher may take to report a failure before it counts as started. */
  private static final long LAUNCH_WAIT_MILLIS = 3_000;

  private BrowserOpener() {}

  /**
   * The command that opens {@code url}.
   *
   * @param url the page
   * @param osName the {@code os.name} system property
   * @return the program and its arguments, or {@code null} for a URL that is not {@code http} or
   *     {@code https}
   */
  public static @Nullable List<String> command(URI url, String osName) {
    String scheme = url.getScheme() == null ? "" : url.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      return null;
    }
    String os = osName.toLowerCase(Locale.ROOT);
    if (os.startsWith("windows")) {
      return List.of("rundll32", "url.dll,FileProtocolHandler", url.toString());
    }
    if (os.startsWith("mac")) {
      return List.of("open", url.toString());
    }
    return List.of("xdg-open", url.toString());
  }

  /**
   * Launches the browser on {@code url}.
   *
   * @param url the page
   * @return whether a launcher started (and did not fail at once); not whether the page loaded
   */
  public static boolean open(URI url) {
    List<String> command = command(url, System.getProperty("os.name", ""));
    if (command == null) {
      return false;
    }
    try {
      Process process =
          new ProcessBuilder(command)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      process.getOutputStream().close(); // nothing to read from us
      // A launcher with no browser behind it (xdg-open on a server) fails within a moment; one
      // that is still running has handed the page to a browser.
      if (process.waitFor(LAUNCH_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
        return process.exitValue() == 0;
      }
      return true;
    } catch (IOException | RuntimeException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CliIo.Cancelled();
    }
  }
}
