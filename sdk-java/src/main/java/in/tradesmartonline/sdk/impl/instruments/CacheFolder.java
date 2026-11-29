package in.tradesmartonline.sdk.impl.instruments;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Where a script master is saved (sdk-behaviour.md §8.1): {@code <folder>/<EXCH>_symbols.txt}, the
 * folder being {@code destDir} when given, else {@code instruments_dir}, else the user cache
 * folder: {@code $XDG_CACHE_HOME/tradesmart} (an absolute value only; fallback {@code
 * ~/.cache/tradesmart}) on Linux and macOS, {@code %LOCALAPPDATA%\tradesmart\Cache} (fallback
 * {@code ~\AppData\Local\tradesmart\Cache}) on Windows, as the JavaScript SDK, so the files are
 * shared across SDKs. A leading {@code ~} in {@code destDir} or {@code instruments_dir} is the home
 * folder. The environment and the platform are injected, so every rule is tested on any machine.
 * Not API.
 */
public final class CacheFolder {

  private static final String DIR_NAME = "tradesmart";

  private CacheFolder() {}

  /**
   * The script-master file of {@code code}.
   *
   * @param code the exchange code (already checked)
   * @param destDir the caller's folder, or {@code null}
   * @param config the configuration ({@code instruments_dir})
   * @param env the environment to read
   * @param platform whose rules apply
   * @return the file's path
   * @throws ConfigurationException when the home folder is needed and its variable is not set
   */
  public static Path target(
      String code,
      @Nullable String destDir,
      ClientConfig config,
      Function<String, @Nullable String> env,
      Platform platform) {
    String configured = config.instrumentsDir();
    Path folder =
        destDir != null
            ? expandUser(destDir, env, platform)
            : configured != null ? expandUser(configured, env, platform) : resolve(env, platform);
    return folder.resolve(code + "_symbols.txt");
  }

  /**
   * The user cache folder for script masters.
   *
   * @param env the environment to read
   * @param platform whose rules apply
   * @return the folder
   * @throws ConfigurationException when the home folder is needed and its variable is not set
   */
  public static Path resolve(Function<String, @Nullable String> env, Platform platform) {
    FileSystem fs = FileSystems.getDefault();
    if (platform == Platform.WINDOWS) {
      String local = value(env, "LOCALAPPDATA");
      Path base =
          local != null
              ? fs.getPath(local)
              : home(env, platform).resolve("AppData").resolve("Local");
      return base.resolve(DIR_NAME).resolve("Cache");
    }
    String xdg = value(env, "XDG_CACHE_HOME");
    Path base =
        xdg != null && xdg.startsWith("/")
            ? fs.getPath(xdg)
            : home(env, platform).resolve(".cache");
    return base.resolve(DIR_NAME);
  }

  /** {@code folder} with a leading {@code ~} (alone or before a separator) as the home folder. */
  static Path expandUser(String folder, Function<String, @Nullable String> env, Platform platform) {
    if (folder.equals("~")) {
      return home(env, platform);
    }
    if (folder.startsWith("~/") || folder.startsWith("~\\")) {
      return home(env, platform).resolve(folder.substring(2));
    }
    return Path.of(folder);
  }

  /** The home folder: {@code USERPROFILE} on Windows, {@code HOME} elsewhere. */
  private static Path home(Function<String, @Nullable String> env, Platform platform) {
    String name = platform == Platform.WINDOWS ? "USERPROFILE" : "HOME";
    String home = value(env, name);
    if (home == null) {
      throw new ConfigurationException(
          "cannot find the home folder for the script master: "
              + name
              + " is not set; set it, or set instruments_dir");
    }
    return Path.of(home);
  }

  /** An environment value without surrounding whitespace; {@code null} when unset or blank. */
  private static @Nullable String value(Function<String, @Nullable String> env, String name) {
    String text = env.apply(name);
    if (text == null) {
      return null;
    }
    String stripped = text.strip();
    return stripped.isEmpty() ? null : stripped;
  }
}
