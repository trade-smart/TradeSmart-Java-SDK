package in.tradesmartonline.sdk.liveorders;

import static java.nio.charset.StandardCharsets.UTF_8;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.transport.JdkTransport;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.impl.transport.TransportFailure;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.Args;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.ErrorContext;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.Log;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.Masker;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.Params;
import in.tradesmartonline.sdk.liveorders.DriverProtocol.Unreplyable;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The Java live-order driver (specifications/live-driver.md, protocol 2): a child process the
 * live-order harness (the UAT live-order matrix) starts to execute its state-changing calls with
 * this SDK's blocking client. JSON lines in on standard input, JSON lines out on standard output
 * (nothing else is ever written there), masked logs on standard error.
 *
 * <p>What this program never does: hold or re-implement a gate (the harness decides whether an
 * order may be sent), send a call the harness did not ask for, send two calls for one request, try
 * a call again, batch, or look an order up after an ambiguous reply. One request is exactly one SDK
 * call. It refuses to start, exit status 2, before any client exists unless the harness's per-run
 * nonce ({@value #NONCE_ENV}) and both order opt-ins are set. An unclear outcome of a
 * state-changing call is {@code OrderStatusUnknownError}, never a guess.
 *
 * <p>The protocol stream is the real standard output, taken first; standard output and standard
 * error are then both a masking stream on the real standard error, so no library or logging backend
 * can write on the protocol channel. (A JVM fatal-error banner can still reach the real standard
 * output, but only once the driver is dead; the harness reads that as a broken reply.)
 *
 * <p>The client is built as {@code TradeSmart.fromEnv()} builds it (the same resolution of the
 * {@code TRADESMART_*} variables and the saved login, for the environment the harness selected)
 * with the SDK's own transport, wrapped in a {@link WireTap} that records each response body: the
 * protocol needs the wire body of every write, which the SDK's return value does not carry.
 *
 * <p>Test code (built by the {@code driver} profile of pom.xml into {@code target/driver-classes},
 * run on the SDK's classes and its runtime jars only); never part of the SDK jar.
 */
public final class Driver {

  /** The harness's per-run nonce. */
  public static final String NONCE_ENV = "TRADESMART_LIVE_DRIVER_RUN";

  /**
   * The run's per-minute order limit, set by the harness only when the owner's mock-only rate
   * switch is on (live-driver.md, "Order rate"): a plain integer from 10 to 600, else the driver
   * refuses to start. Read only from the process environment; the harness's own switch variable
   * ({@code TRADESMART_LIVE_MOCK_ORDER_RATE}) is never read here.
   */
  public static final String ORDER_RATE_ENV = "TRADESMART_LIVE_DRIVER_ORDER_RATE";

  /** Exit status: standard input ended. */
  public static final int OK = 0;

  /** Exit status: a protocol violation (no reply was written for it). */
  public static final int VIOLATION = 1;

  /** Exit status: refused to start (nothing was written to standard output). */
  public static final int REFUSED = 2;

  /** The longest request line read (a longer one is a violation). */
  static final int MAX_LINE = 1_000_000;

  private static final String PRODUCTION = "production";
  private static final Pattern ENV_NAME = Pattern.compile("[a-z0-9-]+");
  private static final List<String> URL_VARIABLES =
      List.of("TRADESMART_ENV_BASE_URL", "TRADESMART_ENV_WS_URL", "TRADESMART_ENV_AUTHORIZE_URL");
  private static final Pattern INTEGER = Pattern.compile("-?(?:0|[1-9][0-9]*)");

  // The SDKs require the per-minute limit to be at least the per-second one (10): 1 to 9 refuse.
  private static final int MIN_ORDER_RATE = 10;
  private static final int MAX_ORDER_RATE = 600;
  private static final String ORDER_RATE_RANGE = "from 10 to 600";
  // ASCII digits only, no sign, no leading zero; matches() takes the whole text, so nothing may
  // surround it (not even a newline).
  private static final Pattern ORDER_RATE = Pattern.compile("[1-9][0-9]{0,2}");

  private Driver() {}

  // ------------------------------------------------------------------ the program

  /**
   * The driver: refuses or serves, then exits with the status.
   *
   * @param args ignored
   */
  public static void main(String[] args) {
    System.exit(launch(System.getenv(), Driver::buildFromEnvironment));
  }

  /**
   * The whole program on the process streams: takes the protocol stream first, points standard
   * output and standard error at a masking stream on the real standard error, then {@link #run}.
   *
   * @param env the environment
   * @param builder builds the client once the start-up checks pass
   * @return the exit status
   */
  public static int launch(Map<String, String> env, Builder builder) {
    PrintStream protocol = System.out;
    PrintStream realErr = System.err;
    Masker masker = new Masker(Masker.envSecrets(env));
    DriverProtocol.RedactingOutput masked = new DriverProtocol.RedactingOutput(realErr, masker);
    PrintStream err = new PrintStream(masked, true, UTF_8);
    System.setOut(err);
    System.setErr(err);
    try {
      return run(env, input(System.in), protocol, new Log(err, masker), builder);
    } finally {
      err.flush();
      try {
        masked.drain();
      } catch (IOException e) {
        // standard error is gone: nothing left to tell
      }
      protocol.flush();
    }
  }

  /**
   * Refuses (exit 2) before any client exists unless the nonce and both opt-ins are set; else
   * builds the client, serves the protocol and closes the client.
   *
   * @param env the environment
   * @param in the request lines
   * @param out the protocol stream
   * @param log where the masked logs go
   * @param builder builds the client
   * @return the exit status
   */
  public static int run(
      Map<String, String> env, BufferedReader in, PrintStream out, Log log, Builder builder) {
    log.masker().add(env.get(NONCE_ENV));
    String refusal = startRefusal(env);
    if (refusal != null) {
      log.line(refusal);
      return REFUSED;
    }
    Built built;
    try {
      built = builder.build(env);
    } catch (Throwable t) {
      log.line(
          "could not build the client: " + t.getClass().getSimpleName() + ": " + t.getMessage());
      return REFUSED;
    }
    for (String secret : built.secrets()) {
      log.masker().add(secret);
    }
    try {
      DriverProtocol.Hello hello =
          DriverProtocol.Hello.of(
              built.environment(),
              built.client().clientId(),
              Objects.requireNonNull(env.get(NONCE_ENV)));
      return serve(in, out, built.client(), hello, built.tap(), log);
    } finally {
      try {
        built.close().run();
      } catch (RuntimeException e) {
        log.line("driver: closing the client failed: " + e.getClass().getSimpleName());
      }
    }
  }

  /**
   * Why the driver must not start (live-driver.md, "Start-up refusal"), or {@code null}.
   *
   * @param env the environment
   * @return the refusal, one line
   */
  public static @Nullable String startRefusal(Map<String, String> env) {
    String nonce = env.get(NONCE_ENV);
    if (nonce == null || nonce.isBlank()) {
      return "refusing to start: "
          + NONCE_ENV
          + " is not set (the live-order harness gives each run a nonce; a driver started by hand"
          + " has none)";
    }
    for (String name : List.of("TRADESMART_LIVE_TESTS", "TRADESMART_LIVE_ORDER_TESTS")) {
      if (!"1".equals(env.get(name))) {
        return "refusing to start: " + name + " must be 1 (both order opt-ins)";
      }
    }
    String rate = env.get(ORDER_RATE_ENV);
    if (rate != null && orderRate(rate) == null) {
      return "refusing to start: "
          + ORDER_RATE_ENV
          + " must be a plain integer "
          + ORDER_RATE_RANGE
          + " (the harness sets it only with the mock-only rate switch on)";
    }
    return null;
  }

  /**
   * The harness's per-minute order limit: a plain integer 10 to 600 (ASCII digits, no sign, no
   * leading zero, nothing around it).
   *
   * @param text the value of {@link #ORDER_RATE_ENV}
   * @return the rate, or {@code null} for anything else
   */
  private static @Nullable Integer orderRate(String text) {
    if (!ORDER_RATE.matcher(text).matches()) {
      return null;
    }
    int rate = Integer.parseInt(text);
    return rate >= MIN_ORDER_RATE && rate <= MAX_ORDER_RATE ? rate : null;
  }

  /**
   * The request lines of {@code in}: UTF-8, strictly (an invalid byte is a protocol violation).
   *
   * @param in the stream
   * @return the reader
   */
  public static BufferedReader input(InputStream in) {
    CharsetDecoder decoder =
        UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    return new BufferedReader(new InputStreamReader(in, decoder));
  }

  // ------------------------------------------------------------------ the protocol loop

  /**
   * Serves the protocol: writes the handshake, then answers one request at a time, each before the
   * next is read, with exactly one SDK call. Returns 0 when {@code in} ends, 1 on a protocol
   * violation (a line that is not a JSON object, a request without an integer {@code id} or a
   * method, {@code args} that is not an object, an unknown method, a last line without its newline,
   * input that is not UTF-8, a line over 1,000,000 characters): that line gets no reply and no
   * call.
   *
   * @param in the request lines
   * @param out the protocol stream
   * @param client the SDK client (built on {@code tap})
   * @param hello the handshake
   * @param tap the client's wire tap: the response body of each request
   * @param log where the masked logs go
   * @return the exit status
   */
  public static int serve(
      BufferedReader in,
      PrintStream out,
      TradeSmart client,
      DriverProtocol.Hello hello,
      WireTap tap,
      Log log) {
    log.masker().add(hello.run());
    log.masker().add(hello.clientId());
    if (!send(out, hello.line())) {
      log.line("driver: the protocol stream is closed");
      return VIOLATION;
    }
    while (true) {
      Line line;
      try {
        line = readLine(in);
      } catch (Violation v) {
        return violation(log, v.getMessage());
      } catch (IOException e) {
        return violation(
            log, "input that is not UTF-8 text (" + e.getClass().getSimpleName() + ")");
      }
      if (line == null) {
        return OK;
      }
      if (!line.terminated()) {
        return violation(log, "the last line has no newline");
      }
      Request request;
      try {
        request = Request.parse(line.text());
      } catch (Violation v) {
        return violation(log, v.getMessage());
      }
      String reply;
      try {
        reply = DriverProtocol.json(answer(request, client, tap, log));
      } catch (Throwable t) {
        reply = DriverProtocol.fallbackReply(request.id(), request.write());
      }
      if (!send(out, reply)) {
        log.line("driver: the protocol stream is closed");
        return VIOLATION;
      }
    }
  }

  private static int violation(Log log, @Nullable String reason) {
    log.line("driver: protocol violation: " + reason);
    return VIOLATION;
  }

  private static boolean send(PrintStream out, String line) {
    byte[] bytes = (line + "\n").getBytes(UTF_8);
    out.write(bytes, 0, bytes.length);
    out.flush();
    return !out.checkError();
  }

  /** One line: its text and whether its newline came (the last line may lack it). */
  private record Line(String text, boolean terminated) {}

  /**
   * A protocol violation; its message is the reason (it quotes at most an unknown method name, cut
   * to 40 characters, and is masked when logged).
   */
  private static final class Violation extends Exception {
    private static final long serialVersionUID = 1L;

    Violation(String message) {
      super(message);
    }
  }

  private static @Nullable Line readLine(BufferedReader in) throws IOException, Violation {
    StringBuilder text = new StringBuilder();
    while (true) {
      int c = in.read();
      if (c < 0) {
        return text.length() == 0 ? null : new Line(text.toString(), false);
      }
      if (c == '\n') {
        return new Line(text.toString(), true);
      }
      if (text.length() >= MAX_LINE) {
        throw new Violation("a line longer than " + MAX_LINE + " characters");
      }
      text.append((char) c);
    }
  }

  /** A request: its id, method, arguments and whether it is a state-changing call. */
  private record Request(
      long id, String method, Map<String, @Nullable Object> args, boolean write) {

    static Request parse(String line) throws Violation {
      Object message;
      try {
        message = DriverProtocol.parse(line);
      } catch (RuntimeException e) {
        throw new Violation("a line that is not JSON");
      }
      if (!(message instanceof Map<?, ?> map)) {
        throw new Violation("a line that is not a JSON object");
      }
      long id;
      if (map.get("id") instanceof JsonNumber n && INTEGER.matcher(n.text()).matches()) {
        try {
          id = Long.parseLong(n.text());
        } catch (NumberFormatException e) {
          throw new Violation("a request whose id is not a 64-bit integer");
        }
      } else {
        throw new Violation("a request without an integer id");
      }
      if (!(map.get("method") instanceof String method) || method.isEmpty()) {
        throw new Violation("a request without a method");
      }
      Object args = map.get("args");
      if (args != null && !(args instanceof Map)) {
        throw new Violation("args is not an object");
      }
      Call call = Table.CALLS.get(method);
      if (call == null) {
        throw new Violation(
            "unknown method " + (method.length() > 40 ? method.substring(0, 40) + "..." : method));
      }
      @SuppressWarnings("unchecked")
      Map<String, @Nullable Object> values =
          args == null ? Map.of() : (Map<String, @Nullable Object>) args;
      boolean write =
          call.kind() != Kind.READ
              || (method.equals("request") && Boolean.TRUE.equals(values.get("state_changing")));
      return new Request(id, method, values, write);
    }
  }

  /** The reply to one request: exactly one SDK call, its result or its error. */
  private static Map<String, @Nullable Object> answer(
      Request request, TradeSmart client, WireTap tap, Log log) {
    Call call = Objects.requireNonNull(Table.CALLS.get(request.method()));
    tap.reset();
    int handedOver = tap.handedOver();
    int writes = tap.writes();
    Map<String, @Nullable Object> reply = new LinkedHashMap<>();
    reply.put("id", request.id());
    try {
      Object value = call.body().call(client, new Args(request.args()));
      switch (call.kind()) {
        case WRITE -> {
          // A success is reported only with the wire body of its one request (the harness acts on
          // the body, never on the result).
          List<WireTap.Entry> seen = tap.entries();
          if (!(value instanceof String id)
              || seen.size() != 1
              || !seen.get(0).endpoint().equals(call.endpoint())
              || tap.writes() - writes != 1) {
            throw new Unreplyable(
                "the SDK answered "
                    + request.method()
                    + " but its wire body was not seen exactly once");
          }
          reply.put("result", id);
          reply.put("raw", DriverProtocol.wireBody(seen.get(0).body()));
          reply.put("http_status", (long) seen.get(0).status());
        }
        case SLICED -> reply.put("result", sliced((SlicedOrderResult) value, tap, log.masker()));
        case READ -> reply.put("result", DriverProtocol.result(value));
      }
    } catch (Throwable t) {
      reply.remove("result");
      reply.remove("raw");
      reply.remove("http_status");
      if (DriverProtocol.contractName(t) == null && !(t instanceof DriverProtocol.ArgumentError)) {
        log.line(
            "driver: "
                + request.method()
                + ": unexpected "
                + t.getClass().getName()
                + ": "
                + t.getMessage());
      }
      ErrorContext ctx =
          new ErrorContext(
              request.method(),
              request.write(),
              tap.handedOver() != handedOver,
              tap.writes() != writes,
              log.masker(),
              partial -> sliced(partial, tap, log.masker()));
      reply.put("error", DriverProtocol.error(t, ctx));
    } finally {
      Thread.interrupted(); // an interrupt never reaches the next call
    }
    return reply;
  }

  /** A sliced result with the wire body of every placed slice (in order, one per order id). */
  private static Map<String, @Nullable Object> sliced(
      SlicedOrderResult result, WireTap tap, Masker masker) {
    List<WireTap.Entry> placed = new ArrayList<>();
    for (WireTap.Entry entry : tap.entries()) {
      if (entry.endpoint().equals("PlaceOrder")) {
        placed.add(entry);
      }
    }
    List<String> ids = result.orderIds();
    if (placed.size() < ids.size()) {
      throw new Unreplyable("fewer wire bodies than placed slices");
    }
    List<Map<String, @Nullable Object>> slices = new ArrayList<>();
    for (int i = 0; i < ids.size(); i++) {
      Map<String, @Nullable Object> slice = new LinkedHashMap<>();
      slice.put("order_id", ids.get(i));
      slice.put("raw", DriverProtocol.wireBody(placed.get(i).body()));
      slice.put("http_status", (long) placed.get(i).status());
      slices.add(slice);
    }
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    out.put("requested_quantity", result.requestedQuantity());
    out.put("slice_quantities", List.copyOf(result.sliceQuantities()));
    out.put("order_ids", List.copyOf(ids));
    out.put("placed_quantity", result.placedQuantity());
    out.put("unsent_quantity", result.unsentQuantity());
    out.put("complete", result.complete());
    Throwable error = result.error();
    // The failing slice's own error, as the SDK classified it (one slice: never a partial result).
    out.put(
        "error",
        error == null
            ? null
            : DriverProtocol.error(
                error,
                new ErrorContext(
                    "place_order",
                    true,
                    true,
                    false,
                    masker,
                    partial -> {
                      throw new Unreplyable("a slice has no partial result");
                    })));
    out.put("slices", slices);
    return out;
  }

  // ------------------------------------------------------------------ the methods

  /** One protocol method's SDK call. */
  @FunctionalInterface
  interface Body {
    @Nullable Object call(TradeSmart c, Args a);
  }

  /** How a method's reply is built. */
  enum Kind {
    /** A state-changing call that returns an id: the reply carries its wire body. */
    WRITE,
    /** {@code place_sliced_order}: the result carries one wire body per placed slice. */
    SLICED,
    /** A read: the result as returned. */
    READ
  }

  private record Call(Kind kind, String endpoint, Body body) {}

  private static Map.Entry<String, Call> write(String method, String endpoint, Body body) {
    return Map.entry(method, new Call(Kind.WRITE, endpoint, body));
  }

  private static Map.Entry<String, Call> sliced(String method, Body body) {
    return Map.entry(method, new Call(Kind.SLICED, "PlaceOrder", body));
  }

  private static Map.Entry<String, Call> read(String method, Body body) {
    return Map.entry(method, new Call(Kind.READ, "", body));
  }

  /** A read without arguments: one sent anyway is refused before the call. */
  private static Map.Entry<String, Call> read(String method, NoArgs body) {
    return read(
        method,
        (c, a) -> {
          a.done();
          return body.call(c);
        });
  }

  /** One protocol method's SDK call, for a method without arguments. */
  @FunctionalInterface
  interface NoArgs {
    @Nullable Object call(TradeSmart c);
  }

  /**
   * Every protocol method, by its contract (snake_case) name: exactly one SDK call each, with every
   * argument converted (and an unknown one refused) before the call: a call's last argument is
   * {@code a.last(...)}, or its parameter object's builder refuses the rest.
   */
  private static final class Table {
    static final Map<String, Call> CALLS =
        Collections.unmodifiableMap(
            new LinkedHashMap<>(
                Map.ofEntries(
                    // ---- the call table (DriverScanTest: one c.method( per entry)
                    write(
                        "place_order", "PlaceOrder", (c, a) -> c.placeOrder(Params.placeOrder(a))),
                    sliced(
                        "place_sliced_order",
                        (c, a) -> c.placeSlicedOrder(Params.placeSlicedOrder(a))),
                    write(
                        "modify_order",
                        "ModifyOrder",
                        (c, a) -> c.modifyOrder(a.required("order_id"), Params.modifyOrder(a))),
                    write(
                        "cancel_order",
                        "CancelOrder",
                        (c, a) -> c.cancelOrder(a.last(a.required("order_id")))),
                    write(
                        "exit_order",
                        "ExitSNOOrder",
                        (c, a) ->
                            c.exitOrder(a.required("order_id"), a.last(a.required("product")))),
                    write("place_gtt", "PlaceGTTOrder", (c, a) -> c.placeGtt(Params.placeGtt(a))),
                    write(
                        "modify_gtt",
                        "ModifyGTTOrder",
                        (c, a) -> c.modifyGtt(a.required("alert_id"), Params.modifyGtt(a))),
                    write(
                        "cancel_gtt",
                        "CancelGTTOrder",
                        (c, a) -> c.cancelGtt(a.last(a.required("alert_id")))),
                    write("place_oco", "PlaceOCOOrder", (c, a) -> c.placeOco(Params.placeOco(a))),
                    write(
                        "modify_oco",
                        "ModifyOCOOrder",
                        (c, a) -> c.modifyOco(a.required("alert_id"), Params.modifyOco(a))),
                    write(
                        "cancel_oco",
                        "CancelOCOOrder",
                        (c, a) -> c.cancelOco(a.last(a.required("alert_id")))),
                    read("profile", c -> c.profile()),
                    read("margins", c -> c.margins()),
                    read("positions", c -> c.positions()),
                    read("holdings", (c, a) -> c.holdings(Params.holdings(a))),
                    read("orders", c -> c.orders()),
                    read("order_history", (c, a) -> c.orderHistory(a.last(a.required("order_id")))),
                    read("trades", c -> c.trades()),
                    read("order_margin", (c, a) -> c.orderMargin(Params.orderMargin(a))),
                    read("pending_gtts", c -> c.pendingGtts()),
                    read("triggered_gtts", c -> c.triggeredGtts()),
                    read("gtt_alert_types", c -> c.gttAlertTypes()),
                    read(
                        "search_instruments",
                        (c, a) -> c.searchInstruments(a.last(a.required("text")))),
                    read(
                        "quote",
                        (c, a) -> c.quote(a.required("exchange"), a.last(a.required("token")))),
                    read(
                        "security_info",
                        (c, a) ->
                            c.securityInfo(a.required("exchange"), a.last(a.required("token")))),
                    read(
                        "option_chain",
                        (c, a) ->
                            c.optionChain(
                                a.required("exchange"),
                                a.required("tradingsymbol"),
                                a.requiredDecimal("strike_price"),
                                a.last(a.requiredCount("count")))),
                    read(
                        "historical_data",
                        (c, a) ->
                            c.historicalData(
                                a.required("exchange"),
                                a.required("token"),
                                Params.historicalData(a))),
                    read(
                        "daily_history",
                        (c, a) ->
                            c.dailyHistory(
                                a.required("exchange"),
                                a.required("tradingsymbol"),
                                a.requiredTime("from_date"),
                                a.last(a.requiredTime("to_date")))),
                    read("instruments", (c, a) -> c.instruments(a.last(a.required("exchange")))),
                    read(
                        "download_instruments",
                        (c, a) ->
                            c.downloadInstruments(
                                a.required("exchange"), Params.downloadInstruments(a))),
                    read(
                        "request",
                        (c, a) ->
                            c.request(a.required("endpoint"), Params.payload(a), Params.request(a)))
                    // ---- end of the call table
                    )));

    private Table() {}
  }

  /** {@return the protocol methods the driver answers} */
  public static Set<String> methods() {
    return Table.CALLS.keySet();
  }

  /** {@return the state-changing protocol methods} */
  public static Set<String> writes() {
    Set<String> out = new java.util.LinkedHashSet<>();
    Table.CALLS.forEach(
        (method, call) -> {
          if (call.kind() != Kind.READ) {
            out.add(method);
          }
        });
    return out;
  }

  // ------------------------------------------------------------------ the client

  /** Builds the driver's client from the environment, once the start-up checks have passed. */
  @FunctionalInterface
  public interface Builder {

    /**
     * Builds the client.
     *
     * @param env the environment
     * @return the client and what goes with it
     * @throws Exception when it cannot be built (the driver then refuses, exit 2)
     */
    Built build(Map<String, String> env) throws Exception;
  }

  /**
   * A built client.
   *
   * @param client the SDK client (its transport is {@code tap})
   * @param tap the client's wire tap
   * @param environment the environment it was built for ({@code uat}, {@code production})
   * @param secrets secret values to mask in every log and error text (the token)
   * @param close closes the client and anything it owns
   */
  public record Built(
      TradeSmart client, WireTap tap, String environment, List<String> secrets, Runnable close) {

    /** Copies the secrets. */
    public Built {
      Objects.requireNonNull(client, "client");
      Objects.requireNonNull(tap, "tap");
      Objects.requireNonNull(environment, "environment");
      secrets = List.copyOf(secrets);
      Objects.requireNonNull(close, "close");
    }
  }

  /** A start-up refusal with a message that names no secret. */
  public static final class Refusal extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the refusal.
     *
     * @param message why
     */
    public Refusal(String message) {
      super(message);
    }
  }

  /**
   * The driver's client: the SDK's blocking client with the production wiring (system clock,
   * monotonic limiter clock, real sleeping, the SDK's loggers) and {@code tap} as its transport.
   *
   * @param clientId the client id
   * @param token an {@link AccessToken} or the token text
   * @param config the configuration
   * @param tap the transport
   * @return the client
   */
  public static TradeSmart client(String clientId, Object token, ClientConfig config, WireTap tap) {
    TradeSmart.Options.Builder options = TradeSmart.Options.builder().config(config);
    if (token instanceof AccessToken accessToken) {
      options.accessToken(accessToken);
    } else if (token instanceof String text) {
      options.accessToken(text);
    } else {
      throw new IllegalArgumentException("token must be an AccessToken or a String");
    }
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            tap,
            Clock.systemUTC(),
            RateLimiter.monotonicClock(),
            Sleeper.system(),
            SdkLog.of("tradesmart.orders"),
            SdkLog.of("tradesmart.transport"),
            SdkLog.of("tradesmart"));
    return ClientFactories.sync(clientId, options.build(), wiring);
  }

  /**
   * The live client, as {@code TradeSmart.fromEnv()} builds it for the environment the harness
   * selected ({@link #planEnvironment}): the same resolution of the client id, the token and the
   * saved login, on the SDK's own transport (a {@code JdkTransport} with its own HTTP client; a
   * fresh single-use one for each script-master download, as the SDK's own client has), through a
   * {@link WireTap}. Without a usable login it refuses: the driver never logs in.
   *
   * @param env the environment
   * @return the client
   */
  public static Built buildFromEnvironment(Map<String, String> env) {
    Platform platform = Platform.current();
    Path cwd = Path.of("").toAbsolutePath();
    Clock clock = Clock.systemUTC();
    EnvironmentPlan plan = planEnvironment(env, platform, cwd, clock);
    ClientConfig config = plan.config();
    ResolvedCredentials login =
        EnvResolver.resolve(
            config.environment(),
            platform,
            cwd,
            clock,
            EnvResolver.Kind.CLIENT,
            config.checkTokenExpiry());
    Object token;
    String text;
    if (login.envToken() != null) {
      text = login.envToken().reveal();
      token = text;
    } else if (login.savedToken() != null) {
      token = login.savedToken();
      text = login.savedToken().accessToken().reveal();
    } else {
      throw new Refusal(
          "no usable login ("
              + login.missingTokenReason()
              + "); log in first: the driver never logs in");
    }
    WireTap tap =
        new WireTap(new JdkTransport(config, null), () -> JdkTransport.forSingleDownload(config));
    TradeSmart client;
    try {
      client = client(login.clientId(), token, config, tap);
    } catch (RuntimeException e) {
      tap.close();
      throw e;
    }
    List<String> secrets = new ArrayList<>(Masker.envSecrets(plan.env()));
    secrets.add(text);
    return new Built(client, tap, plan.name(), secrets, client::close);
  }

  /**
   * The environment the harness selected.
   *
   * @param name {@code production}, or the lower-case {@code TRADESMART_ENV} name
   * @param config the client settings for it (its URLs; {@code environment()} reads {@link #env})
   * @param env the environment the client is built from (the environment's own token file set)
   */
  public record EnvironmentPlan(String name, ClientConfig config, Map<String, String> env) {}

  /**
   * The environment the harness selected, planned as the live-order harness plans its own client:
   * {@code TRADESMART_ENV} unset or {@code production} keeps the {@code TRADESMART_BASE_URL}
   * override; any other name needs {@code TRADESMART_ENV_BASE_URL}, {@code TRADESMART_ENV_WS_URL}
   * and {@code TRADESMART_ENV_AUTHORIZE_URL} ({@code TRADESMART_ENV_SCRIPT_MASTER_URL} optional),
   * never a fallback to production, and keeps its login in {@code <token folder>/<env>-token.json}.
   * Outside production an explicit {@code TRADESMART_TOKEN_FILE} that is the production token file
   * (links followed) or is named {@code token.json} (any case) is refused, and so are {@code
   * TRADESMART_ACCESS_TOKEN} in the shell and a {@code TRADESMART_CLIENT_ID} that differs from the
   * client id of the environment's token file. Nothing is built here.
   *
   * @param given the environment
   * @param platform whose token-file rules apply
   * @param cwd the current folder
   * @param clock this computer's clock (to read the saved login)
   * @return the plan
   * @throws Refusal when the environment cannot be used
   */
  public static EnvironmentPlan planEnvironment(
      Map<String, String> given, Platform platform, Path cwd, Clock clock) {
    Map<String, String> env = new HashMap<>(given);
    String name = value(given, "TRADESMART_ENV").toLowerCase(Locale.ROOT);
    if (name.isEmpty()) {
      name = PRODUCTION;
    }
    if (!ENV_NAME.matcher(name).matches()) {
      throw new Refusal(
          "TRADESMART_ENV=\""
              + name
              + "\" is not a valid environment name (use lower-case letters, digits and hyphens"
              + " only)");
    }
    // Only the harness sets it (the owner's mock-only rate switch); unset, the SDK default stands
    // (600 order calls a minute: place, modify, cancel and exit together).
    // The per-second limit stays the SDK's.
    String rateText = given.get(ORDER_RATE_ENV);
    Integer rate = rateText == null ? null : orderRate(rateText);
    if (rateText != null && rate == null) {
      throw new Refusal(ORDER_RATE_ENV + " must be a plain integer " + ORDER_RATE_RANGE);
    }
    if (name.equals(PRODUCTION)) {
      ClientConfig.Builder config = ClientConfig.builder();
      if (rate != null) {
        config.orderRateLimitPerMinute(rate);
      }
      String base = value(given, "TRADESMART_BASE_URL");
      if (!base.isEmpty()) {
        config.baseUrl(base);
      }
      Map<String, String> planned = Map.copyOf(env);
      return new EnvironmentPlan(name, config.environment(planned::get).build(), planned);
    }
    List<String> missing = new ArrayList<>();
    for (String variable : URL_VARIABLES) {
      if (value(given, variable).isEmpty()) {
        missing.add(variable);
      }
    }
    if (!missing.isEmpty()) {
      throw new Refusal("TRADESMART_ENV=" + name + " needs: " + String.join(", ", missing));
    }
    Map<String, String> withoutOverride = new HashMap<>(given);
    withoutOverride.remove(TokenFile.ENV_VAR);
    Path productionFile = TokenFile.resolvePath(withoutOverride::get, platform, cwd);
    Path tokenFile;
    if (!value(given, TokenFile.ENV_VAR).isEmpty()) {
      tokenFile = TokenFile.resolvePath(given::get, platform, cwd);
      if (sameFile(tokenFile, productionFile, platform)) {
        throw new Refusal(
            "TRADESMART_ENV="
                + name
                + ": TRADESMART_TOKEN_FILE is the production token file; unset it (each"
                + " environment keeps its own login)");
      }
      if (String.valueOf(tokenFile.getFileName()).equalsIgnoreCase("token.json")) {
        throw new Refusal(
            "TRADESMART_ENV="
                + name
                + ": TRADESMART_TOKEN_FILE is named token.json (the production login's name);"
                + " unset it");
      }
    } else {
      tokenFile = productionFile.resolveSibling(name + "-token.json");
    }
    if (!value(given, "TRADESMART_ACCESS_TOKEN").isEmpty()) {
      throw new Refusal(
          "TRADESMART_ENV="
              + name
              + ": TRADESMART_ACCESS_TOKEN is set in the shell; it would bypass "
              + tokenFile.getFileName()
              + " and could send another environment's token; unset it");
    }
    String clientId = value(given, "TRADESMART_CLIENT_ID");
    if (!clientId.isEmpty()) {
      StoredLogin saved = null;
      try {
        saved = TokenFile.read(tokenFile, clock).orElse(null);
      } catch (ConfigurationException e) {
        // the client reports the unusable file itself
      }
      if (saved != null && !saved.clientId().equalsIgnoreCase(clientId)) {
        throw new Refusal(
            "TRADESMART_ENV="
                + name
                + ": TRADESMART_CLIENT_ID differs from the client id in "
                + tokenFile.getFileName()
                + "; unset it (the environment's login names its own client id)");
      }
    }
    env.put(TokenFile.ENV_VAR, tokenFile.toString());
    Map<String, String> planned = Map.copyOf(env);
    ClientConfig.Builder config =
        ClientConfig.builder()
            .baseUrl(value(given, "TRADESMART_ENV_BASE_URL"))
            .wsUrl(value(given, "TRADESMART_ENV_WS_URL"))
            .authorizeUrl(value(given, "TRADESMART_ENV_AUTHORIZE_URL"));
    if (rate != null) {
      config.orderRateLimitPerMinute(rate);
    }
    String master = value(given, "TRADESMART_ENV_SCRIPT_MASTER_URL");
    if (!master.isEmpty()) {
      config.scriptMasterBaseUrl(master);
    }
    return new EnvironmentPlan(name, config.environment(planned::get).build(), planned);
  }

  private static String value(Map<String, String> env, String name) {
    String value = env.get(name);
    return value == null ? "" : value.strip();
  }

  /** Whether two paths name the same file: links followed, case folded on Windows. */
  private static boolean sameFile(Path a, Path b, Platform platform) {
    String x = real(a).toString();
    String y = real(b).toString();
    return platform == Platform.WINDOWS ? x.equalsIgnoreCase(y) : x.equals(y);
  }

  /** {@code path} with the links of its longest existing part resolved. */
  private static Path real(Path path) {
    Path absolute = path.toAbsolutePath().normalize();
    Path existing = absolute;
    List<Path> rest = new ArrayList<>();
    while (existing != null && !Files.exists(existing)) {
      Path name = existing.getFileName();
      if (name != null) {
        rest.add(0, name);
      }
      existing = existing.getParent();
    }
    if (existing == null) {
      return absolute;
    }
    Path out;
    try {
      out = existing.toRealPath();
    } catch (IOException e) {
      return absolute;
    }
    for (Path name : rest) {
      out = out.resolve(name);
    }
    return out;
  }

  // ------------------------------------------------------------------ the wire tap

  /**
   * The driver client's transport: {@code inner} (the SDK's own), recording the status and body of
   * every REST response (a POST) and counting the requests handed over, the state-changing ones
   * apart. It never sends anything itself and never changes a request or a response; a
   * script-master download (a GET) goes to a transport from {@code downloads} and is not recorded.
   * {@link #reset()} forgets the recorded bodies (the driver calls it before each request, so only
   * the current call's bodies are kept). No lock is held while a request is in flight.
   */
  public static final class WireTap implements Transport {

    /**
     * One recorded response.
     *
     * @param endpoint the endpoint (the last part of the URL path)
     * @param status the HTTP status
     * @param body the body bytes
     */
    @SuppressWarnings("ArrayRecordComponent") // recorded, never compared
    public record Entry(String endpoint, int status, byte[] body) {}

    private final Transport inner;
    private final Supplier<Transport> downloads;
    private final List<Entry> entries = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger handedOver = new AtomicInteger();
    private final AtomicInteger writes = new AtomicInteger();

    /**
     * A tap on {@code inner}.
     *
     * @param inner the transport REST calls go to
     * @param downloads a transport for each script-master download (closed after it)
     */
    public WireTap(Transport inner, Supplier<Transport> downloads) {
      this.inner = Objects.requireNonNull(inner, "inner");
      this.downloads = Objects.requireNonNull(downloads, "downloads");
    }

    /** Forgets the recorded responses. */
    public void reset() {
      entries.clear();
    }

    /** {@return the responses recorded since the last reset, in order} */
    public List<Entry> entries() {
      synchronized (entries) {
        return List.copyOf(entries);
      }
    }

    /** {@return how many requests were handed over so far} */
    public int handedOver() {
      return handedOver.get();
    }

    /** {@return how many state-changing requests were handed over so far} */
    public int writes() {
      return writes.get();
    }

    private SendOptions counted(SendOptions options) {
      return new SendOptions(
          options.stateChanging(),
          () -> {
            handedOver.incrementAndGet();
            if (options.stateChanging()) {
              writes.incrementAndGet();
            }
            options.onSent().run();
          },
          options.idleBodyTimeout(),
          options.totalTimeout());
    }

    private void record(PreparedRequest request, RawResponse response) {
      String path = request.uri().getRawPath();
      String endpoint = path == null ? "" : path.substring(path.lastIndexOf('/') + 1);
      entries.add(new Entry(endpoint, response.status(), response.bodyBytes()));
    }

    @Override
    public RawResponse send(PreparedRequest request, SendOptions options) throws TransportFailure {
      if (request.body() == null) {
        try (Transport download = downloads.get()) {
          return download.send(request, counted(options));
        }
      }
      RawResponse response = inner.send(request, counted(options));
      record(request, response);
      return response;
    }

    /**
     * Not used by the driver, whose client is blocking and calls {@link #send}. The future returned
     * is a dependent stage of the inner exchange, so cancelling it does not cancel that exchange as
     * the {@code Transport} contract asks: this tap must not back an async client.
     */
    @Override
    public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
      if (request.body() == null) {
        Transport download = downloads.get();
        return download
            .sendAsync(request, counted(options))
            .whenComplete((response, error) -> download.close());
      }
      return inner
          .sendAsync(request, counted(options))
          .thenApply(
              response -> {
                record(request, response);
                return response;
              });
    }

    @Override
    public boolean isClosed() {
      return inner.isClosed();
    }

    @Override
    public void close() {
      inner.close();
    }

    @Override
    public String toString() {
      return "WireTap[" + inner + "]";
    }
  }
}
