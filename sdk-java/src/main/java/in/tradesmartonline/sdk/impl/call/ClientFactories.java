package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TradeSmart;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Builds a client wired to a given {@link ClientCore.Wiring} from another SDK package (the offline
 * broker), without a public constructor taking internal types. {@code TradeSmart} and {@code
 * AsyncTradeSmart} register their package-private constructors when their class is initialised;
 * {@link #sync} and {@link #async} initialise the class first, so a registration is always there.
 * Not API.
 */
public final class ClientFactories {

  /**
   * Builds one client.
   *
   * @param <T> the client class
   */
  @FunctionalInterface
  public interface Factory<T> {

    /**
     * Builds the client.
     *
     * @param clientId the client id
     * @param options the token, keys and configuration
     * @param wiring what the client is wired to
     * @return the client
     */
    T create(String clientId, TradeSmart.Options options, ClientCore.Wiring wiring);
  }

  private static final AtomicReference<@Nullable Factory<TradeSmart>> SYNC =
      new AtomicReference<>();
  private static final AtomicReference<@Nullable Factory<AsyncTradeSmart>> ASYNC =
      new AtomicReference<>();

  private ClientFactories() {}

  /**
   * Registers how {@code TradeSmart} is built, once.
   *
   * @param factory its package-private constructor
   * @throws IllegalStateException when a different factory is already registered
   */
  public static void registerSync(Factory<TradeSmart> factory) {
    register(SYNC, factory, "TradeSmart");
  }

  /**
   * Registers how {@code AsyncTradeSmart} is built, once.
   *
   * @param factory its package-private constructor
   * @throws IllegalStateException when a different factory is already registered
   */
  public static void registerAsync(Factory<AsyncTradeSmart> factory) {
    register(ASYNC, factory, "AsyncTradeSmart");
  }

  /**
   * Sets {@code slot} to {@code factory} once; registering the same factory again is a no-op.
   *
   * @param <T> the factory type
   * @param slot where the factory is kept
   * @param factory the factory
   * @param type the class it builds, for the message
   * @throws IllegalStateException when a different factory is already registered (only the class's
   *     own static initialiser registers, so a second one is a bug, never silently ignored)
   */
  @SuppressWarnings("ReferenceEquality") // the same factory object, not an equal one
  public static <T> void register(AtomicReference<@Nullable T> slot, T factory, String type) {
    Objects.requireNonNull(factory, "factory");
    if (!slot.compareAndSet(null, factory) && slot.get() != factory) {
      throw new IllegalStateException(type + " already registered a different factory");
    }
  }

  /**
   * A blocking client wired to {@code wiring}.
   *
   * @param clientId the client id
   * @param options the token, keys and configuration
   * @param wiring what the client is wired to
   * @return the client
   */
  public static TradeSmart sync(
      String clientId, TradeSmart.Options options, ClientCore.Wiring wiring) {
    return registered(SYNC, TradeSmart.class).create(clientId, options, wiring);
  }

  /**
   * An async client wired to {@code wiring}.
   *
   * @param clientId the client id
   * @param options the token, keys and configuration
   * @param wiring what the client is wired to
   * @return the client
   */
  public static AsyncTradeSmart async(
      String clientId, TradeSmart.Options options, ClientCore.Wiring wiring) {
    return registered(ASYNC, AsyncTradeSmart.class).create(clientId, options, wiring);
  }

  private static <T> Factory<T> registered(
      AtomicReference<@Nullable Factory<T>> slot, Class<T> type) {
    @Nullable Factory<T> factory = slot.get();
    if (factory == null) {
      try {
        // Initialising the class runs its static initialiser, which registers the factory.
        Class.forName(type.getName(), true, type.getClassLoader());
      } catch (ClassNotFoundException e) {
        throw new IllegalStateException(type.getSimpleName() + " cannot be loaded", e);
      }
      factory = slot.get();
    }
    if (factory == null) {
      throw new IllegalStateException(type.getSimpleName() + " registered no factory");
    }
    return factory;
  }
}
