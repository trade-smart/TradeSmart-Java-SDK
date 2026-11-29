package in.tradesmartonline.sdk.impl.call;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Reaches the {@link ClientCore} of a public client from another SDK package (the stream classes'
 * {@code fromClient}), without a public accessor on the client. {@code TradeSmart} and {@code
 * AsyncTradeSmart} register themselves when their class is initialised, which has happened before
 * any instance exists.
 */
public final class ClientCores {

  private static final Map<Class<?>, Function<Object, ClientCore>> ACCESS =
      new ConcurrentHashMap<>();

  private ClientCores() {}

  /**
   * Registers how to reach the core of a client class; the first registration of a class wins.
   *
   * @param <T> the client class
   * @param type the client class
   * @param access returns the core of an instance
   */
  public static <T> void register(Class<T> type, Function<T, ClientCore> access) {
    ACCESS.putIfAbsent(type, client -> access.apply(type.cast(client)));
  }

  /**
   * The core of a registered client.
   *
   * @param client a {@code TradeSmart} or {@code AsyncTradeSmart}
   * @return its core
   * @throws IllegalArgumentException for any other object
   */
  public static ClientCore of(Object client) {
    Function<Object, ClientCore> access = ACCESS.get(Objects.requireNonNull(client).getClass());
    if (access == null) {
      throw new IllegalArgumentException("not a TradeSmart client");
    }
    return access.apply(client);
  }
}
