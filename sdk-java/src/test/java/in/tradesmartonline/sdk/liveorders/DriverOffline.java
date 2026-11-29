package in.tradesmartonline.sdk.liveorders;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.testing.BrokerState;
import in.tradesmartonline.sdk.impl.testing.BrokerTransport;
import in.tradesmartonline.sdk.impl.testing.Replies;
import in.tradesmartonline.sdk.impl.testing.RestRoutes;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.testing.Drill;
import in.tradesmartonline.sdk.testing.Drills;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * TEST ONLY: the live-order driver wired to the offline broker, for the offline end-to-end check of
 * the driver seam that the live-order harness's own tests run. It is the same program as {@link
 * Driver} (the real {@link Driver#launch}: the nonce and opt-in refusal, the handshake, the
 * protocol loop and the wire tap), with one difference: the client's transport is the offline
 * broker's in-memory one ({@code BrokerTransport} on a {@code BrokerState} of its own, as the
 * offline broker wires its own clients), so nothing here can reach a network. No socket is opened,
 * no login is read and no real credential exists. The account id the handshake reports is {@code
 * TRADESMART_LIVE_ORDER_ACCOUNT} of the given (fake) environment, so the harness's account match
 * passes; the environment name is {@code TRADESMART_ENV} ({@code production} when unset).
 *
 * <p>Test controls (this program's environment only): {@value #PLACE_ENV} sets how new orders are
 * booked ({@code open}, {@code pending}, {@code reject}); {@value #DRILL_ENV} arms one failure for
 * the next call of an endpoint, as {@code Endpoint:drill} ({@code PlaceOrder:reject}, {@code
 * PlaceOrder:timeoutAfterSend}, {@code CancelOrder:serverError}, ...).
 */
public final class DriverOffline {

  /** How new orders are booked. */
  public static final String PLACE_ENV = "OFFLINE_DRIVER_PLACE";

  /** One failure for the next call of an endpoint: {@code Endpoint:drill}. */
  public static final String DRILL_ENV = "OFFLINE_DRIVER_DRILL";

  /** The synthetic login of the offline client (valid for 24 hours). */
  static final String TOKEN = "offline-driver-token-0001";

  private static final String OPTION = "NIFTY27NOV27C24000";
  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
  private static final double NO_WAIT = 0.001;

  private static final Map<String, Supplier<Drill>> DRILLS =
      Map.of(
          "reject", () -> Drills.reject("RMS:Margin Exceeds"),
          "timeoutAfterSend", Drills::timeoutAfterSend,
          "connectError", Drills::connectError,
          "rateLimit", Drills::rateLimit,
          "serverError", Drills::serverError,
          "badBody", Drills::badBody,
          "sessionExpired", Drills::sessionExpired);

  private DriverOffline() {}

  /**
   * The offline driver: refuses or serves on the offline broker, then exits with the status.
   *
   * @param args ignored
   */
  public static void main(String[] args) {
    System.exit(Driver.launch(System.getenv(), DriverOffline::build));
  }

  /**
   * The offline client for {@code env}.
   *
   * @param env the (fake) environment
   * @return the client on the offline broker
   */
  public static Driver.Built build(Map<String, String> env) {
    return build(env, inner -> inner);
  }

  /**
   * The offline client for {@code env}, its broker transport wrapped by {@code around} (tests).
   *
   * @param env the (fake) environment
   * @param around wraps the broker's transport
   * @return the client on the offline broker
   */
  public static Driver.Built build(Map<String, String> env, UnaryOperator<Transport> around) {
    String clientId = value(env, "TRADESMART_LIVE_ORDER_ACCOUNT");
    if (clientId.isEmpty()) {
      throw new Driver.Refusal("TRADESMART_LIVE_ORDER_ACCOUNT is not set");
    }
    BrokerState state = new BrokerState(clientId);
    state.addInstrument(
        "NFO",
        "2003",
        Replies.instrumentRow(
            "NFO",
            "2003",
            OPTION,
            75,
            "0.05",
            "OPTIDX",
            LocalDate.of(2027, 11, 25),
            24000,
            "CE",
            "NIFTY",
            Map.of("frzqty", 1801)));
    state.addInstrument(
        "NSE",
        "3045",
        Replies.instrumentRow(
            "NSE", "3045", "ITC-EQ", 1, "0.05", "EQ", null, null, null, null, Map.of()));
    String place = value(env, PLACE_ENV);
    if (!place.isEmpty()) {
      state.defaultPlace(place);
    }
    String armed = value(env, DRILL_ENV);
    if (!armed.isEmpty()) {
      String[] parts = armed.split(":", 2);
      Supplier<Drill> drill = parts.length == 2 ? DRILLS.get(parts[1]) : null;
      if (drill == null) {
        throw new Driver.Refusal(DRILL_ENV + " is not Endpoint:drill with a known drill");
      }
      state.failNext(parts[0], drill.get());
    }
    Path folder;
    try {
      folder = Files.createTempDirectory("tradesmart-offline-driver-");
    } catch (IOException e) {
      throw new UncheckedIOException("could not create the offline script-master folder", e);
    }
    OffsetDateTime issued = OffsetDateTime.now(IST);
    AccessToken token = AccessToken.of(TOKEN, issued, issued.plusHours(24));
    ClientConfig config =
        ClientConfig.builder()
            .baseUrl(RestRoutes.BASE_URL)
            .authorizeUrl(RestRoutes.AUTHORIZE_URL)
            .scriptMasterBaseUrl(RestRoutes.SCRIPT_MASTER_URL)
            .wsUrl("wss://" + RestRoutes.HOST + "/NorenWSAPI/")
            .backoffBase(NO_WAIT)
            .backoffCap(NO_WAIT)
            .maxRetries(0)
            .instrumentsDir(folder.toString())
            .build();
    Transport inner = around.apply(new BrokerTransport(new RestRoutes(state), state));
    Driver.WireTap tap = new Driver.WireTap(inner, () -> ScriptMaster.unclosed(inner));
    TradeSmart client = Driver.client(clientId, token, config, tap);
    String environment = value(env, "TRADESMART_ENV").toLowerCase(Locale.ROOT);
    List<String> secrets = new ArrayList<>(DriverProtocol.Masker.envSecrets(env));
    secrets.add(TOKEN);
    return new Driver.Built(
        client,
        tap,
        environment.isEmpty() ? "production" : environment,
        secrets,
        () -> {
          client.close();
          delete(folder);
        });
  }

  private static String value(Map<String, String> env, String name) {
    String value = env.get(name);
    return value == null ? "" : value.strip();
  }

  private static void delete(Path folder) {
    try (Stream<Path> paths = Files.walk(folder)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException | UncheckedIOException e) {
      // a folder that cannot be removed stays; it holds only synthetic data
    }
  }
}
