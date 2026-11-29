package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.Cleaner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * What an offline broker leaves behind, and its cleanup (sdk-behaviour.md §16 "Lifecycle"): the
 * stream server is stopped and the private script-master folder deleted, by the broker's {@code
 * close()} or, for a broker never closed, by a {@link Cleaner} once neither the broker nor any
 * client or stream it built is reachable (each of them holds the broker). The action refers to the
 * folder and the server only, never to the broker, or the broker could never be collected. Runs
 * once. Not API.
 */
public final class BrokerCleanup implements Runnable {

  /** One daemon thread, {@code tradesmart-offline-cleaner}, for every broker of the JVM. */
  private static final Cleaner CLEANER =
      Cleaner.create(
          action -> {
            Thread thread = new Thread(action, "tradesmart-offline-cleaner");
            thread.setDaemon(true);
            return thread;
          });

  private static final SdkLog LOG = SdkLog.of("tradesmart");

  private final Path folder;
  private final WsServer server;
  private final AtomicBoolean done = new AtomicBoolean();

  private BrokerCleanup(Path folder, WsServer server) {
    this.folder = folder;
    this.server = server;
  }

  /**
   * Registers the cleanup of {@code broker}'s folder and server; call {@link
   * Cleaner.Cleanable#clean} on the result to run it now (at most once either way).
   *
   * @param broker the broker whose collection runs the cleanup
   * @param folder its private script-master folder
   * @param server its stream server
   * @return the registration
   */
  public static Cleaner.Cleanable register(Object broker, Path folder, WsServer server) {
    return CLEANER.register(
        Objects.requireNonNull(broker, "broker"),
        new BrokerCleanup(Objects.requireNonNull(folder), Objects.requireNonNull(server)));
  }

  /** Stops the server and deletes the folder; a folder that cannot be removed stays. */
  @Override
  public void run() {
    if (!done.compareAndSet(false, true)) {
      return;
    }
    try {
      server.close();
    } finally {
      deleteFolder(folder);
    }
  }

  private static void deleteFolder(Path folder) {
    try (Stream<Path> paths = Files.walk(folder)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException | UncheckedIOException e) {
      // a folder that cannot be removed stays; it holds only synthetic data
      LOG.debug("OfflineBroker could not delete its script-master folder");
    }
  }

  @Override
  public String toString() {
    return "BrokerCleanup[" + (done.get() ? "done" : "pending") + "]";
  }
}
