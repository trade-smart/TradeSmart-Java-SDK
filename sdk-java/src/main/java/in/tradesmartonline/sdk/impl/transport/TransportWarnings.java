package in.tradesmartonline.sdk.impl.transport;

import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The WARNs on {@code tradesmart.transport} about settings that can expose the access token
 * (docs/security.md). Not API.
 *
 * <ul>
 *   <li>JVM diagnostics, once per JVM and property: {@code jdk.httpclient.HttpClient.log} with
 *       {@code headers}, {@code content}, {@code frames} or {@code all} prints the request headers
 *       ({@code Authorization: Bearer ...}); {@code javax.net.debug}, any value, can dump the
 *       decrypted TLS traffic; {@code jdk.internal.httpclient.debug} and {@code
 *       jdk.internal.httpclient.websocket.debug} set to {@code true} print the client's internal
 *       debug output. Checked when a transport or a stream is built. The message names the
 *       property, never its value. Not exhaustive: other JVM or logging switches can print traffic
 *       too.
 *   <li>Plaintext URLs, once per setting and URL: an {@code http://} or {@code ws://} URL whose
 *       host is not loopback (the literal {@code localhost}, {@code 127.0.0.0/8} or {@code ::1}; no
 *       name is looked up). Checked when a configuration is built; plaintext stays accepted (the
 *       contract allows it). The message names the setting, never the URL.
 * </ul>
 *
 * <p>The SDK never changes or clears these properties. A warning never throws.
 */
public final class TransportWarnings {

  /** The JDK HTTP client's logging property. */
  static final String HTTP_CLIENT_LOG = "jdk.httpclient.HttpClient.log";

  /** The JSSE debugging property. */
  static final String JAVAX_NET_DEBUG = "javax.net.debug";

  /** The JDK HTTP client's internal debug switch. */
  static final String INTERNAL_DEBUG = "jdk.internal.httpclient.debug";

  /** The JDK WebSocket client's internal debug switch. */
  static final String INTERNAL_WS_DEBUG = "jdk.internal.httpclient.websocket.debug";

  private static final SdkLog LOG = SdkLog.of("tradesmart.transport");

  private static final AtomicBoolean HTTP_CLIENT_LOG_WARNED = new AtomicBoolean();
  private static final AtomicBoolean NET_DEBUG_WARNED = new AtomicBoolean();
  private static final AtomicBoolean INTERNAL_DEBUG_WARNED = new AtomicBoolean();
  private static final AtomicBoolean INTERNAL_WS_DEBUG_WARNED = new AtomicBoolean();

  /** At most this many {@code setting|url} keys are remembered; past it, each one warns again. */
  private static final int PLAINTEXT_KEYS_MAX = 64;

  private static final Set<String> PLAINTEXT_WARNED = ConcurrentHashMap.newKeySet();

  private static final Pattern IPV4_LOOPBACK =
      Pattern.compile(
          "127\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){2}");

  private TransportWarnings() {}

  /** Checks the JVM properties as the JVM has them now; at most one WARN each per JVM. */
  public static void checkJvmDiagnostics() {
    checkJvmDiagnostics(LOG, System::getProperty);
  }

  /**
   * Checks the properties through {@code property} (a name to its value, {@code null} when unset)
   * and logs to {@code log}; the once-per-JVM guards are the same as {@link
   * #checkJvmDiagnostics()}.
   */
  static void checkJvmDiagnostics(SdkLog log, Function<String, @Nullable String> property) {
    if (httpClientLogPrintsSecrets(read(property, HTTP_CLIENT_LOG))
        && HTTP_CLIENT_LOG_WARNED.compareAndSet(false, true)) {
      log.warn(
          "the JVM property "
              + HTTP_CLIENT_LOG
              + " is set to log request headers or frames: the JDK HTTP client may print the"
              + " access token; remove it outside debugging");
    }
    if (read(property, JAVAX_NET_DEBUG) != null && NET_DEBUG_WARNED.compareAndSet(false, true)) {
      log.warn(
          "the JVM property "
              + JAVAX_NET_DEBUG
              + " is set: TLS debugging may print the access token and other secrets; remove it"
              + " outside debugging");
    }
    checkInternalDebug(log, property, INTERNAL_DEBUG, INTERNAL_DEBUG_WARNED);
    checkInternalDebug(log, property, INTERNAL_WS_DEBUG, INTERNAL_WS_DEBUG_WARNED);
  }

  /** One WARN per JVM when the JDK-internal debug switch {@code name} is {@code true}. */
  private static void checkInternalDebug(
      SdkLog log, Function<String, @Nullable String> property, String name, AtomicBoolean warned) {
    String value = read(property, name);
    if (value != null
        && value.trim().equalsIgnoreCase("true")
        && warned.compareAndSet(false, true)) {
      log.warn(
          "the JVM property "
              + name
              + " is set to true: the JDK HTTP client's debug output may print the access token;"
              + " remove it outside debugging");
    }
  }

  /** A property's value, or {@code null} when it is unset or cannot be read. */
  private static @Nullable String read(Function<String, @Nullable String> property, String name) {
    try {
      return property.apply(name);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Whether a value of {@code jdk.httpclient.HttpClient.log} makes the JDK print request headers or
   * bodies, read as a comma-separated list, each item trimmed and compared ignoring case: {@code
   * headers}, {@code content}, {@code all}, or {@code frames} with or without its {@code :}
   * sub-list. A close reading of the JDK's documented values, not a copy of its parser.
   *
   * @param value the property's value, or {@code null} when it is not set
   * @return {@code true} when the token could be printed
   */
  static boolean httpClientLogPrintsSecrets(@Nullable String value) {
    if (value == null) {
      return false;
    }
    for (String item : value.split(",", -1)) {
      String v = item.trim().toLowerCase(Locale.ROOT);
      if (v.equals("headers")
          || v.equals("content")
          || v.equals("all")
          || v.equals("frames")
          || v.startsWith("frames:")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Logs one WARN when {@code url} is {@code http://} or {@code ws://} and its host is not
   * loopback; at most once per setting and URL per JVM.
   *
   * @param setting the setting's name ({@code base_url}, {@code ws_url}, ...)
   * @param url its value, already checked to start with a known scheme
   */
  public static void checkPlaintextUrl(String setting, String url) {
    checkPlaintextUrl(LOG, setting, url);
  }

  /** As {@link #checkPlaintextUrl(String, String)}, logging to {@code log}. */
  static void checkPlaintextUrl(SdkLog log, String setting, String url) {
    String scheme;
    if (url.startsWith("http://")) {
      scheme = "http";
    } else if (url.startsWith("ws://")) {
      scheme = "ws";
    } else {
      return;
    }
    if (loopbackHost(host(url))) {
      return;
    }
    String key = setting + "|" + url;
    if (PLAINTEXT_WARNED.contains(key)) {
      return;
    }
    if (PLAINTEXT_WARNED.size() < PLAINTEXT_KEYS_MAX && !PLAINTEXT_WARNED.add(key)) {
      return; // another thread warned first
    }
    log.warn(
        setting
            + " uses plaintext "
            + scheme
            + ":// to a host that is not loopback: "
            + exposure(setting)
            + "; use "
            + scheme
            + "s://");
  }

  /** What travels over {@code setting}'s URL, so the WARN says what is actually exposed. */
  private static String exposure(String setting) {
    return switch (setting) {
      case "base_url" -> "the access token, orders and login codes would be sent unencrypted";
      case "ws_url" ->
          "the access token, market data and order updates would be sent unencrypted and could"
              + " be read or changed";
      case "authorize_url" -> "the login page would load unencrypted and could be read or changed";
      case "script_master_base_url" ->
          "the instrument lists would be downloaded unencrypted and could be changed in transit";
      default -> "traffic to it is unencrypted and can be read or changed";
    };
  }

  /** The URL's host, or {@code ""} when it has none or does not parse (then it is not loopback). */
  private static String host(String url) {
    try {
      String host = URI.create(url).getHost();
      return host == null ? "" : host;
    } catch (IllegalArgumentException e) {
      return "";
    }
  }

  /**
   * Whether {@code host} is loopback by its literal text: {@code localhost} (any case), a dotted
   * {@code 127.x.x.x} address, or {@code ::1} (with or without brackets). No name is looked up.
   */
  static boolean loopbackHost(String host) {
    String h = host.toLowerCase(Locale.ROOT);
    if (h.startsWith("[") && h.endsWith("]")) {
      h = h.substring(1, h.length() - 1);
    }
    return h.equals("localhost") || h.equals("::1") || IPV4_LOOPBACK.matcher(h).matches();
  }

  /** Forgets every warning given, so a test sees them again. Tests only. */
  static void resetForTests() {
    HTTP_CLIENT_LOG_WARNED.set(false);
    NET_DEBUG_WARNED.set(false);
    INTERNAL_DEBUG_WARNED.set(false);
    INTERNAL_WS_DEBUG_WARNED.set(false);
    PLAINTEXT_WARNED.clear();
  }
}
