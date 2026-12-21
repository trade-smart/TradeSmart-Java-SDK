import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.models.Limits;
import in.tradesmartonline.sdk.models.Quote;
import in.tradesmartonline.sdk.models.ScripMatch;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.models.UserDetails;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Sandbox check (read-only): profile, funds, one quote and up to three live ticks. Run it once
 * after your first sandbox login to see that the switch, the login and the stream all work. It
 * places no order.
 *
 * <p>Set-up (see docs/sandbox.md): get sandbox access from TradeSmart, then log in with {@code java
 * -jar tradesmart-2.3.0.jar login --sandbox}. The program asks for the sandbox itself
 * ({@code apiEnvironment(SANDBOX)}), so it reads only the TRADESMART_SANDBOX_* variables or the
 * saved sandbox login, never your production login.
 *
 * <p>Exit codes: 0 once the sandbox answered the reads and the stream connected (a quiet sandbox
 * that sends fewer than three ticks in 30 seconds is not a failure: the program says how many
 * arrived); 1 on any SDK error, including no usable sandbox login; and 1 when NSE RELIANCE-EQ is
 * not found, on purpose: the sandbox shares production's script master, so a missing symbol means
 * a broken setup.
 *
 * <pre>java -jar tradesmart-2.3.0.jar login --sandbox
 * java -cp tradesmart-2.3.0.jar:slf4j-api-2.jar SandboxCheck.java</pre>
 */
public class SandboxCheck {
  private static final int TICKS_WANTED = 3;
  private static final int TICK_WAIT_SECONDS = 30;

  public static void main(String[] args) {
    System.exit(run());
  }

  private static int run() {
    ClientConfig config = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build();
    try (TradeSmart client = TradeSmart.fromEnv(config)) {
      System.out.println("Environment: " + client.apiEnvironment().wire());
      UserDetails profile = client.profile();
      System.out.println("Profile:     " + profile.uname());
      Limits limits = client.margins();
      System.out.println("Cash:        " + limits.cash());

      String token = null;
      for (ScripMatch m : client.searchInstruments("RELIANCE-EQ")) {
        if ("NSE".equals(m.exchange()) && "RELIANCE-EQ".equals(m.tradingsymbol())) {
          token = m.token();
        }
      }
      if (token == null) {
        System.err.println("NSE RELIANCE-EQ was not found in the sandbox.");
        return 1;
      }
      Quote quote = client.quote(Exchange.NSE, token);
      System.out.println("RELIANCE-EQ: last price " + quote.lastPrice());

      return watch(client, token);
    } catch (TradeSmartException e) {
      // No usable sandbox login (or it expired at 06:00 IST), a refusal, a network failure, ...
      System.err.println("Sandbox check failed: " + e.getMessage());
      return 1;
    }
  }

  /** Waits up to 30 seconds for three ticks on the sandbox client's own stream. */
  private static int watch(TradeSmart client, String token) {
    AtomicInteger ticks = new AtomicInteger();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    StreamListener listener =
        new StreamListener() {
          @Override
          public void onTouchline(StreamMessage message) {
            if (message instanceof TouchlineAck ack) {
              // The subscription's acknowledgement (the snapshot), not a tick.
              System.out.println("Snapshot:    " + ack.exchange() + "|" + ack.token());
            } else if (message instanceof TouchlineFeed feed) {
              int n = ticks.incrementAndGet();
              System.out.println(
                  "Tick " + n + ":      " + feed.exchange() + "|" + feed.token() + " " + feed.lastPrice());
              if (n >= TICKS_WANTED) {
                done.countDown();
              }
            }
          }

          @Override
          public void onError(Throwable error) {
            failure.set(error);
            done.countDown();
          }
        };
    // The sandbox client's stream: it connects to the sandbox WebSocket.
    try (TradeSmartStream stream = TradeSmartStream.fromClient(client, listener)) {
      stream.start();
      stream.subscribeTouchline("NSE|" + token);
      done.await(TICK_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (TradeSmartException e) {
      System.err.println("Stream failed: " + e.getMessage());
      return 1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      System.err.println("Interrupted.");
      return 1;
    }
    Throwable error = failure.get();
    if (error != null) {
      System.err.println("Stream error: " + error.getMessage());
      return 1;
    }
    if (ticks.get() < TICKS_WANTED) {
      System.out.println(
          ticks.get()
              + " of "
              + TICKS_WANTED
              + " ticks arrived in "
              + TICK_WAIT_SECONDS
              + " s (the sandbox may be quiet; that is not a failure).");
    }
    System.out.println("Sandbox check passed.");
    return 0;
  }
}
