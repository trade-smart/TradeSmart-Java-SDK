package in.tradesmartonline.sdk.cli;

import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.function.IntConsumer;

/**
 * The jar's {@code Main-Class}: {@code java -jar tradesmart-<version>.jar
 * [login|token-path|logout]}. It only wires the real process into {@link Cli#run} and exits with
 * its code. Runs from the single jar: SLF4J is not needed on the class path.
 */
public final class Main {

  private Main() {}

  /**
   * The shutdown hook behind Ctrl-C: it says "Cancelled." and exits 1, as an interrupted prompt
   * does. A write of the token or the keys in progress ({@link CliIo#saveLock()}) is let finish
   * first, so no temp file holding a secret is left behind; the hook then keeps the lock, so no new
   * write starts. After the command finished it does nothing (a run that finished while the hook
   * waited exits with its own code). The JDK restores the terminal's echo in an earlier hook.
   */
  public static final class CancelHook implements Runnable {

    private static final int RUNNING = -1;

    private final Lock saveLock;
    private final PrintStream err;
    private final IntConsumer halt;
    private final AtomicInteger status = new AtomicInteger(RUNNING);

    /**
     * Creates the hook.
     *
     * @param saveLock held while the token or the keys are written
     * @param err where "Cancelled." goes
     * @param halt ends the JVM with a code ({@code Runtime.getRuntime()::halt})
     */
    public CancelHook(Lock saveLock, PrintStream err, IntConsumer halt) {
      this.saveLock = Objects.requireNonNull(saveLock);
      this.err = Objects.requireNonNull(err);
      this.halt = Objects.requireNonNull(halt);
    }

    /**
     * Records that the command finished.
     *
     * @param exitCode its exit code
     */
    public void finish(int exitCode) {
      status.set(exitCode);
    }

    @Override
    public void run() {
      if (status.get() != RUNNING) {
        return; // System.exit after the command: nothing to do
      }
      saveLock.lock(); // wait for a write in progress; kept: the JVM halts below
      try {
        int finished = status.get();
        if (finished != RUNNING) {
          halt.accept(finished);
          return;
        }
        err.println();
        err.println("Cancelled.");
        err.flush();
        halt.accept(Cli.EXIT_FAILED);
      } finally {
        saveLock.unlock(); // reached only when halt returns (tests)
      }
    }
  }

  /**
   * Runs the command line and exits.
   *
   * @param args the command line
   */
  public static void main(String[] args) {
    CliIo io = CliIo.system();
    CancelHook hook = new CancelHook(io.saveLock(), System.err, Runtime.getRuntime()::halt);
    Runtime.getRuntime().addShutdownHook(new Thread(hook, "tradesmart-cli-cancel"));
    int status = Cli.EXIT_FAILED;
    try {
      status = Cli.run(List.of(args), io);
    } finally {
      hook.finish(status); // also when a VirtualMachineError ends the run: never "Cancelled."
    }
    System.exit(status);
  }
}
