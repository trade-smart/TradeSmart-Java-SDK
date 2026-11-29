package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Builds a stream that keeps an owner alive (the offline broker that made it, sdk-behaviour.md §16
 * "Lifecycle") from another SDK package, without a public constructor for it. {@code
 * TradeSmartStream} and {@code AsyncTradeSmartStream} register their package-private constructors
 * when their class is initialised; {@link #sync} and {@link #async} initialise the class first. Not
 * API.
 */
public final class StreamFactories {

  /** Builds a {@link TradeSmartStream}. */
  @FunctionalInterface
  public interface SyncFactory {

    /**
     * Builds the stream.
     *
     * @param credentials the client id and token
     * @param config the configuration
     * @param listener the callbacks
     * @param owner held by the stream for as long as it exists
     * @param scriptMaster where its live option chains read the script master, or {@code null} for
     *     a real download
     * @return the stream
     */
    TradeSmartStream create(
        StreamEngine.Credentials credentials,
        ClientConfig config,
        StreamListener listener,
        Object owner,
        @Nullable Transport scriptMaster);
  }

  /** Builds an {@link AsyncTradeSmartStream}. */
  @FunctionalInterface
  public interface AsyncFactory {

    /**
     * Builds the stream.
     *
     * @param credentials the client id and token
     * @param options the callbacks (their configuration is replaced by {@code config})
     * @param config the configuration
     * @param owner held by the stream for as long as it exists
     * @param scriptMaster where its live option chains read the script master, or {@code null} for
     *     a real download
     * @return the stream
     */
    AsyncTradeSmartStream create(
        StreamEngine.Credentials credentials,
        AsyncTradeSmartStream.Options options,
        ClientConfig config,
        Object owner,
        @Nullable Transport scriptMaster);
  }

  private static final AtomicReference<@Nullable SyncFactory> SYNC = new AtomicReference<>();
  private static final AtomicReference<@Nullable AsyncFactory> ASYNC = new AtomicReference<>();

  private StreamFactories() {}

  /**
   * Registers how {@code TradeSmartStream} is built, once.
   *
   * @param factory its package-private constructor
   * @throws IllegalStateException when a different factory is already registered
   */
  public static void registerSync(SyncFactory factory) {
    ClientFactories.register(SYNC, factory, "TradeSmartStream");
  }

  /**
   * Registers how {@code AsyncTradeSmartStream} is built, once.
   *
   * @param factory its package-private constructor
   * @throws IllegalStateException when a different factory is already registered
   */
  public static void registerAsync(AsyncFactory factory) {
    ClientFactories.register(ASYNC, factory, "AsyncTradeSmartStream");
  }

  /**
   * A blocking stream that keeps {@code owner} alive.
   *
   * @param credentials the client id and token
   * @param config the configuration
   * @param listener the callbacks
   * @param owner held by the stream
   * @param scriptMaster where its live option chains read the script master, or {@code null}
   * @return the stream (not started)
   */
  public static TradeSmartStream sync(
      StreamEngine.Credentials credentials,
      ClientConfig config,
      StreamListener listener,
      Object owner,
      @Nullable Transport scriptMaster) {
    return registered(SYNC, TradeSmartStream.class)
        .create(credentials, config, listener, owner, scriptMaster);
  }

  /**
   * An async stream that keeps {@code owner} alive.
   *
   * @param credentials the client id and token
   * @param options the callbacks
   * @param config the configuration (replaces the options' one)
   * @param owner held by the stream
   * @param scriptMaster where its live option chains read the script master, or {@code null}
   * @return the stream (not connected)
   */
  public static AsyncTradeSmartStream async(
      StreamEngine.Credentials credentials,
      AsyncTradeSmartStream.Options options,
      ClientConfig config,
      Object owner,
      @Nullable Transport scriptMaster) {
    return registered(ASYNC, AsyncTradeSmartStream.class)
        .create(credentials, options, config, owner, scriptMaster);
  }

  private static <T> T registered(AtomicReference<@Nullable T> slot, Class<?> type) {
    @Nullable T factory = slot.get();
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
