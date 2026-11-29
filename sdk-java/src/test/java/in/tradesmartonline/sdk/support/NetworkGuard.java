package in.tradesmartonline.sdk.support;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Keeps the default test run off the network: loopback only.
 *
 * <p>Three layers. Docker runs the test services with {@code network_mode: none}, the hard block.
 * Every test builds its base URLs (REST and WebSocket) with {@link #checkedUri(String)}, which
 * refuses any host that is not loopback, so a test that points a client elsewhere fails even
 * outside Docker (CI on Windows or macOS). On JDK 18+ a test-only {@code
 * InetAddressResolverProvider} ({@code src/test/java18}) refuses to resolve any non-loopback name;
 * this extension, registered for every test class through {@code META-INF/services}, checks once
 * per JVM that it is installed.
 */
public final class NetworkGuard implements BeforeAllCallback {

  /** The prefix of every refusal; the blocked host follows it. */
  public static final String BLOCKED = "network is blocked in tests: ";

  private static final String SELF_CHECK_HOST = "network-guard-self-check.invalid";
  private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
  private static final Set<String> REFUSED = ConcurrentHashMap.newKeySet();

  /** Created by JUnit's extension auto-detection. */
  public NetworkGuard() {}

  /**
   * True only in the opt-in read-only live run ({@code ./mvnw -o test -Plive}, the {@code live}
   * service, the one test service with a network): pom.xml's live profile starts the test JVM with
   * {@code -Dtradesmart.test.live=true}, every other run with {@code false}. Then the resolver
   * guard resolves every name and this extension does not require it.
   */
  public static boolean liveRun() {
    return Boolean.getBoolean("tradesmart.test.live");
  }

  /** Called by the JDK 18+ resolver guard for every name it refuses. */
  public static void recordRefusal(String host) {
    REFUSED.add(host.toLowerCase(Locale.ROOT));
  }

  /**
   * True when the JDK 18+ resolver guard has refused {@code host} in this JVM. Clients such as
   * {@code HttpClient} resolve through {@code InetSocketAddress}, which drops the resolver's
   * exception, so this is how a test sees that the in-JVM guard (not only Docker) blocked a call.
   */
  public static boolean wasRefused(String host) {
    return REFUSED.contains(host.toLowerCase(Locale.ROOT));
  }

  /**
   * Parses {@code uri} and returns it when its host is loopback ({@code localhost}, {@code
   * 127.x.x.x} or {@code ::1}).
   *
   * @throws IllegalArgumentException with {@code "network is blocked in tests: <host>"} otherwise
   */
  public static URI checkedUri(String uri) {
    URI parsed = URI.create(uri);
    String host = parsed.getHost();
    if (host == null || !isLoopbackName(host)) {
      throw new IllegalArgumentException(BLOCKED + (host == null ? "(no host)" : host));
    }
    return parsed;
  }

  /** True for {@code localhost}, an IPv4 literal in 127/8 and the IPv6 literal {@code ::1}. */
  public static boolean isLoopbackName(String host) {
    String name = host.toLowerCase(Locale.ROOT);
    if (name.startsWith("[") && name.endsWith("]")) {
      name = name.substring(1, name.length() - 1);
    }
    if (name.equals("localhost")) {
      return true;
    }
    if (IPV4.matcher(name).matches()) {
      return name.startsWith("127.");
    }
    return name.equals("::1") || name.equals("0:0:0:0:0:0:0:1");
  }

  @Override
  public void beforeAll(ExtensionContext context) {
    if (Runtime.version().feature() < 18) {
      return; // No resolver SPI on JDK 17: Docker and checkedUri remain.
    }
    if (liveRun()) {
      return; // The live profile (only live-tagged tests): the resolver lets real names through.
    }
    if (!ResolverProbe.ACTIVE) {
      throw new ExtensionConfigurationException(
          "the test-only InetAddressResolverProvider is not installed (src/test/java18 and"
              + " src/test/resources-java18 must be on the test class path on JDK 18+)");
    }
  }

  /**
   * Probes the resolver once per JVM (class initialisation is thread-safe). Concurrent lookups of
   * one name share a single resolution, and the threads that wait get a plain cached failure, so
   * the probe must not run in several test classes at once.
   */
  private static final class ResolverProbe {
    static final boolean ACTIVE = probe();

    private ResolverProbe() {}

    private static boolean probe() {
      try {
        InetAddress.getByName(SELF_CHECK_HOST);
        return false;
      } catch (UnknownHostException e) {
        String message = e.getMessage();
        return message != null && message.contains(BLOCKED);
      }
    }
  }
}
