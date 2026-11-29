package in.tradesmartonline.sdk.impl.auth;

import java.util.Locale;

/**
 * The operating-system family whose file locations apply (sdk-behaviour.md §6.5). Injected wherever
 * a location is computed, so the Windows rules are tested on any machine.
 */
public enum Platform {
  /** Windows: {@code %APPDATA%} and {@code %USERPROFILE%}. */
  WINDOWS,
  /** Everything else: {@code $XDG_CONFIG_HOME} and {@code $HOME}. */
  POSIX;

  /** {@return the platform this JVM runs on} */
  public static Platform current() {
    String os = System.getProperty("os.name", "");
    return os.toLowerCase(Locale.ROOT).startsWith("windows") ? WINDOWS : POSIX;
  }
}
