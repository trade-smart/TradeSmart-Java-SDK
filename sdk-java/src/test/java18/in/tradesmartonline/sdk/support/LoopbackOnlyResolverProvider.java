package in.tradesmartonline.sdk.support;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.stream.Stream;

/**
 * JDK 18+ test-only resolver (loaded through {@code META-INF/services}): resolves loopback names
 * and the machine's own host name with the built-in resolver, and refuses every other name before
 * any DNS lookup with {@code "network is blocked in tests: <host>"}. Compiled only on JDK 18+ (the
 * {@code resolver-guard} profile of pom.xml); {@link NetworkGuard} checks that it is installed. In
 * the opt-in live run ({@link NetworkGuard#liveRun()}, set when the test JVM starts) it is the
 * built-in resolver, unchanged.
 */
public final class LoopbackOnlyResolverProvider extends InetAddressResolverProvider {

  /** Created by {@link java.util.ServiceLoader}. */
  public LoopbackOnlyResolverProvider() {}

  @Override
  public InetAddressResolver get(Configuration configuration) {
    InetAddressResolver builtin = configuration.builtinResolver();
    if (NetworkGuard.liveRun()) {
      return builtin;
    }
    String localHostName = configuration.lookupLocalHostName();
    return new InetAddressResolver() {
      @Override
      public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy)
          throws UnknownHostException {
        if (NetworkGuard.isLoopbackName(host) || host.equalsIgnoreCase(localHostName)) {
          return builtin.lookupByName(host, lookupPolicy);
        }
        NetworkGuard.recordRefusal(host);
        throw new UnknownHostException(NetworkGuard.BLOCKED + host);
      }

      @Override
      public String lookupByAddress(byte[] addr) throws UnknownHostException {
        InetAddress address = InetAddress.getByAddress(addr);
        if (address.isLoopbackAddress()) {
          return builtin.lookupByAddress(addr);
        }
        throw new UnknownHostException(NetworkGuard.BLOCKED + address.getHostAddress());
      }
    };
  }

  @Override
  public String name() {
    return "tradesmart-test-loopback-only";
  }
}
