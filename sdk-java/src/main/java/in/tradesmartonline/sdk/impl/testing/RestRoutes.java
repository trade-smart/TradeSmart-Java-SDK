package in.tradesmartonline.sdk.impl.testing;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.testing.Drill;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;

/**
 * The offline broker's REST routes (sdk-behaviour.md §16): {@code POST {base}/{Endpoint}} answered
 * from a {@link BrokerState}, and {@code GET {script master}/{EXCH}_symbols.txt.zip} with a script
 * master built from the added instruments. The URLs use the reserved {@code .invalid} host, so a
 * client that is not wired to the broker can never reach a real server. Not API.
 */
public final class RestRoutes {

  /** The broker's host. */
  public static final String HOST = "offline.tradesmart.invalid";

  /** The REST base URL the broker's clients use. */
  public static final String BASE_URL = "https://" + HOST + "/NorenWClientAPIv2";

  /** The script-master base URL. */
  public static final String SCRIPT_MASTER_URL = "https://" + HOST;

  /** The authorize URL ({@code loginUrl}). */
  public static final String AUTHORIZE_URL = "https://" + HOST + "/authorize";

  /** The documented empty-book refusal. */
  static final String NO_DATA = "Error Occurred : 5 \"no data\"";

  /** The documented text (with its two spaces). */
  static final String SESSION_EXPIRED = "Session Expired :  Invalid Session Key";

  private static final String BASE_PATH = "/NorenWClientAPIv2/";
  private static final String ZIP_SUFFIX = "_symbols.txt.zip";
  private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
  private static final long DAY_SECONDS = 86_400;
  private static final long IST_SECONDS = 19_800;
  private static final SecureRandom RANDOM = new SecureRandom();

  /** Script-master columns and the instrument key each comes from (BFO names the strike Strike). */
  private static final List<Map.Entry<String, String>> COLUMNS =
      List.of(
          Map.entry("Exchange", "exch"),
          Map.entry("Token", "token"),
          Map.entry("LotSize", "ls"),
          Map.entry("Symbol", "symname"),
          Map.entry("TradingSymbol", "tsym"),
          Map.entry("Expiry", "exd"),
          Map.entry("Instrument", "instname"),
          Map.entry("OptionType", "optt"),
          Map.entry("StrikePrice", "strprc"),
          Map.entry("TickSize", "ti"));

  /**
   * One answer.
   *
   * @param status the HTTP status
   * @param headers the response headers
   * @param body the body bytes
   */
  @SuppressWarnings("ArrayRecordComponent") // built once, read once
  public record Reply(int status, Map<String, List<String>> headers, byte[] body) {}

  /** A drill that is not a reply: the transport turns it into a failure. */
  public static final class DrillFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The drill's kind ({@code CONNECT_ERROR} or {@code TIMEOUT_AFTER_SEND}). */
    private final Drill.Kind kind;

    DrillFailure(Drill.Kind kind) {
      super("OfflineBroker drill: " + kind.name().toLowerCase(Locale.ROOT), null, false, false);
      this.kind = kind;
    }

    /** {@return the drill's kind} */
    public Drill.Kind kind() {
      return kind;
    }
  }

  private final BrokerState state;

  /** One endpoint's answer to a decoded payload. */
  @FunctionalInterface
  private interface Route {
    Reply answer(Map<String, @Nullable Object> payload, OffsetDateTime now);
  }

  private final Map<String, Route> routes = new LinkedHashMap<>();

  /**
   * Routes answering from {@code state}.
   *
   * @param state the broker state
   */
  public RestRoutes(BrokerState state) {
    this.state = state;
    routes.put("GenAcsTok", (p, n) -> genAcsTok(n));
    routes.put("UserDetails", (p, n) -> json(Replies.userDetails(state.clientId(), state.user, n)));
    routes.put("Limits", (p, n) -> json(Replies.limits(state.funds, n)));
    routes.put("Holdings", (p, n) -> holdings());
    routes.put("PositionBook", (p, n) -> rows(copies(state.positions), n));
    routes.put("OrderBook", (p, n) -> orderBook(n));
    routes.put("SingleOrdHist", this::orderHistory);
    routes.put("TradeBook", (p, n) -> rows(copies(state.trades), n));
    routes.put("PlaceOrder", this::place);
    routes.put("ModifyOrder", (p, n) -> outcome(() -> state.modify(p), Replies::orderAck, n));
    routes.put(
        "CancelOrder",
        (p, n) ->
            outcome(
                () -> state.cancelRequest(Replies.text(p.get("norenordno"))),
                Replies::orderAck,
                n));
    routes.put(
        "ExitSNOOrder",
        (p, n) ->
            outcome(
                () -> state.exitRequest(Replies.text(p.get("norenordno"))),
                (id, t) -> Replies.exitAck(t),
                n));
    routes.put(
        "PlaceGTTOrder",
        (p, n) -> invalid(() -> json(Replies.gttAck("Oi created", state.placeGtt(p), n)), n));
    routes.put(
        "ModifyGTTOrder",
        (p, n) ->
            outcome(() -> state.modifyGtt(p), (id, t) -> Replies.gttAck("Oi replaced", id, t), n));
    // The cancel word the test environment answers (sdk-behaviour.md §16 "GTT").
    routes.put(
        "CancelGTTOrder",
        (p, n) ->
            outcome(
                () -> state.cancelGtt(Replies.text(p.get("al_id"))),
                (id, t) -> Replies.gttAck("OI deleted", id, t),
                n));
    // OCO (§16): `Invalid Oi` with an `al_id` and no `emsg` for an unknown or cancelled alert.
    routes.put(
        "PlaceOCOOrder",
        (p, n) -> invalid(() -> json(Replies.gttAck("OI created", state.placeOco(p), n)), n));
    routes.put(
        "ModifyOCOOrder",
        (p, n) ->
            invalid(
                () ->
                    json(
                        Replies.gttAck(
                            state.modifyOco(p) ? "OI replaced" : "Invalid Oi",
                            Replies.text(p.get("al_id")),
                            n)),
                n));
    routes.put(
        "CancelOCOOrder",
        (p, n) -> {
          String alertId = Replies.text(p.get("al_id"));
          return json(
              Replies.gttAck(state.cancelOco(alertId) ? "OI deleted" : "Invalid Oi", alertId, n));
        });
    routes.put("GetPendingGTTOrder", (p, n) -> pendingGtts(n));
    routes.put("GetTrgOi", (p, n) -> triggeredGtts(n));
    routes.put("GetEnabledGTTs", (p, n) -> json(Replies.enabledGtts(n)));
    routes.put("GetQuotes", this::quote);
    routes.put("SearchScrip", this::search);
    routes.put("GetSecurityInfo", this::securityInfo);
    routes.put("GetOptionChain", this::optionChain);
    routes.put("TPSeries", this::tpSeries);
    routes.put("EODChartData", this::eod);
  }

  // ------------------------------------------------------------------ entry

  /**
   * Answers one request. The state's queued stream messages are delivered before this returns.
   *
   * @param method {@code GET} or {@code POST}
   * @param uri the request URL
   * @param body the body bytes ({@code null} for a GET)
   * @return the answer
   * @throws DrillFailure for an armed {@code connect_error} or {@code timeout_after_send} drill
   */
  public Reply handle(String method, URI uri, byte @Nullable [] body) {
    String path = uri.getRawPath() == null ? "" : uri.getRawPath();
    if (HOST.equals(uri.getHost())) {
      if (method.equals("POST") && path.startsWith(BASE_PATH) && body != null) {
        try {
          return rest(path.substring(BASE_PATH.length()), body);
        } finally {
          state.drain();
        }
      }
      if (method.equals("GET") && path.endsWith(ZIP_SUFFIX)) {
        return scriptMaster(path.substring(1, path.length() - ZIP_SUFFIX.length()));
      }
    }
    return notFound();
  }

  private Reply rest(String endpoint, byte[] body) {
    OffsetDateTime now = BrokerState.now();
    Map<String, @Nullable Object> payload = decode(body);
    if (payload == null) {
      // The SDK never sends this; an armed drill stays armed.
      state.record(endpoint, Map.of());
      return notOk("Invalid Input : jData is not a JSON object", now, 200);
    }
    Drill drill = state.takeDrill(endpoint);
    if (drill != null && drill.kind() == Drill.Kind.CONNECT_ERROR) {
      throw new DrillFailure(Drill.Kind.CONNECT_ERROR); // nothing sent, nothing recorded
    }
    state.record(endpoint, payload);
    if (drill == null) {
      return dispatch(endpoint, payload, now);
    }
    if (drill.kind() == Drill.Kind.TIMEOUT_AFTER_SEND) {
      dispatch(endpoint, payload, now); // the call takes effect; the reply is lost
      throw new DrillFailure(Drill.Kind.TIMEOUT_AFTER_SEND);
    }
    return drillReply(drill, now);
  }

  private Reply dispatch(
      String endpoint, Map<String, @Nullable Object> payload, OffsetDateTime now) {
    synchronized (state) {
      if (state.replies.containsKey(endpoint)) {
        return json(state.replies.get(endpoint));
      }
      Route route = routes.get(endpoint);
      if (route == null) {
        return notOk(
            "OfflineBroker does not model " + endpoint + "; set a reply with broker.setReply(...)",
            now,
            200);
      }
      return route.answer(payload, now);
    }
  }

  // ------------------------------------------------------------------ replies

  private static Reply json(@Nullable Object body) {
    return json(body, 200);
  }

  private static Reply json(@Nullable Object body, int status) {
    return new Reply(
        status,
        Map.of("Content-Type", List.of("application/json")),
        JsonWriter.write(body).getBytes(StandardCharsets.UTF_8));
  }

  private static Reply notOk(String message, OffsetDateTime now, int status) {
    return json(Replies.notOk(message, now), status);
  }

  private static Reply notFound() {
    return new Reply(
        404,
        Map.of("Content-Type", List.of("text/plain")),
        "Not Found".getBytes(StandardCharsets.UTF_8));
  }

  /** An HTML error page, as a gateway or proxy sends it (not JSON). */
  private static Reply gatewayPage(int status, String heading) {
    return new Reply(
        status,
        Map.of("Content-Type", List.of("text/html")),
        ("<html><body><h1>" + heading + "</h1></body></html>").getBytes(StandardCharsets.UTF_8));
  }

  private static Reply drillReply(Drill drill, OffsetDateTime now) {
    return switch (drill.kind()) {
      case REJECT ->
          notOk(
              drill.message().isEmpty() ? "Rejected by OfflineBroker" : drill.message(), now, 200);
      case RATE_LIMIT -> {
        Reply reply = notOk("Too many requests", now, 429);
        Duration wait = drill.retryAfter();
        if (wait == null) {
          yield reply;
        }
        long seconds = wait.toSeconds() + (wait.toNanosPart() > 0 ? 1 : 0);
        Map<String, List<String>> headers = new LinkedHashMap<>(reply.headers());
        headers.put("Retry-After", List.of(Long.toString(seconds)));
        yield new Reply(reply.status(), headers, reply.body());
      }
      case SERVER_ERROR ->
          drill.json()
              ? notOk("Internal Server Error", now, drill.status())
              : gatewayPage(drill.status(), drill.status() + " Server Error");
      case BAD_BODY -> gatewayPage(200, "502 Bad Gateway");
      case SESSION_EXPIRED -> notOk(SESSION_EXPIRED, now, 401);
      case CONNECT_ERROR, TIMEOUT_AFTER_SEND -> throw new DrillFailure(drill.kind());
    };
  }

  /** A book reply: the rows, or the documented "no data" {@code Not_Ok} when empty. */
  private static Reply rows(List<Map<String, @Nullable Object>> rows, OffsetDateTime now) {
    return rows.isEmpty() ? notOk(NO_DATA, now, 200) : json(rows);
  }

  private static List<Map<String, @Nullable Object>> copies(
      List<Map<String, @Nullable Object>> rows) {
    List<Map<String, @Nullable Object>> out = new ArrayList<>();
    for (Map<String, @Nullable Object> row : rows) {
      out.add(new LinkedHashMap<>(row));
    }
    return out;
  }

  /** A bad request value as the documented {@code Invalid Input} refusal. */
  private static Reply invalid(java.util.function.Supplier<Reply> call, OffsetDateTime now) {
    try {
      return call.get();
    } catch (IllegalArgumentException e) {
      return notOk("Invalid Input : " + e.getMessage(), now, 200);
    }
  }

  private static Reply outcome(
      java.util.function.Supplier<BrokerState.Outcome> call,
      BiFunction<String, OffsetDateTime, Map<String, @Nullable Object>> ack,
      OffsetDateTime now) {
    return invalid(
        () -> {
          BrokerState.Outcome result = call.get();
          return result.accepted()
              ? json(ack.apply(result.text(), now))
              : notOk(result.text(), now, 200);
        },
        now);
  }

  // ------------------------------------------------------------------ login and account

  private Reply genAcsTok(OffsetDateTime now) {
    String uid = state.clientId();
    String token = "offline-token-" + randomHex();
    Map<String, @Nullable Object> reply = Replies.wire();
    reply.put("USERID", uid);
    reply.put("access_token", token);
    reply.put("expires_in", Long.toString(Expiry.next(now).toEpochSecond()));
    reply.put("refresh_token", "offline-refresh-" + randomHex());
    reply.put("scope", "0");
    reply.put("actid", uid);
    reply.put("uname", Replies.text(state.user.get("uname"), "Offline User"));
    reply.put("prarr", List.of());
    reply.put("exch_prd", List.of());
    reply.put("stat", "Ok");
    reply.put("susertoken", token);
    reply.put("uid", uid);
    reply.put("brnchid", "HO");
    reply.put("totp_set", "1");
    reply.put("orarr", List.of());
    reply.put("exarr", Exchange.values().stream().map(Exchange::wire).toList());
    reply.put("values", List.of());
    reply.put("mws", Map.of());
    reply.put("brkname", "OFFLINE");
    reply.put("lastaccesstime", Replies.epoch(now));
    reply.put("lastpwdtime", "0");
    return json(reply);
  }

  private static String randomHex() {
    byte[] bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  private Reply holdings() {
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (Map<String, @Nullable Object> row : state.holdings) {
      rows.add(Replies.holdingRow(row));
    }
    return json(rows); // empty: [] (observed live)
  }

  // ------------------------------------------------------------------ orders

  private Reply orderBook(OffsetDateTime now) {
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (int i = state.orders.size() - 1; i >= 0; i--) { // newest first
      rows.add(Replies.orderBookRow(state.orders.get(i).history().get(0)));
    }
    return rows(rows, now);
  }

  private Reply orderHistory(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    String id = Replies.text(payload.get("norenordno"));
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (BrokerState.LiveOrder order : state.orders) {
      if (order.id().equals(id)) {
        rows.addAll(copies(order.history()));
      }
    }
    return rows(rows, now);
  }

  private Reply place(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    return invalid(() -> json(Replies.placeAck(state.place(payload).id(), now)), now);
  }

  // ------------------------------------------------------------------ GTT and OCO

  private List<Map<String, @Nullable Object>> alertRows(
      List<Map<String, @Nullable Object>> alerts,
      Function<Map<String, @Nullable Object>, Map<String, @Nullable Object>> build) {
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (Map<String, @Nullable Object> alert : alerts) {
      rows.add(build.apply(alert));
    }
    return rows;
  }

  private @Nullable Map<String, @Nullable Object> instrumentOf(
      Map<String, @Nullable Object> alert) {
    return state.findInstrument(Replies.text(alert.get("exch")), Replies.text(alert.get("tsym")));
  }

  private Reply pendingGtts(OffsetDateTime now) {
    return rows(
        alertRows(state.gtts, g -> Replies.pendingGttRow(g, state.clientId(), instrumentOf(g))),
        now);
  }

  private Reply triggeredGtts(OffsetDateTime now) {
    List<Map<String, @Nullable Object>> rows =
        alertRows(
            state.triggeredGtts,
            g -> Replies.triggeredGttRow(g, state.clientId(), instrumentOf(g)));
    rows.addAll(
        alertRows(
            state.cancelledOcos,
            g -> Replies.cancelledOcoRow(g, state.clientId(), instrumentOf(g))));
    return rows(rows, now);
  }

  // ------------------------------------------------------------------ market data

  private Reply quote(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    Map<String, @Nullable Object> reply =
        state.quote(Replies.text(payload.get("exch")), Replies.text(payload.get("token")));
    return reply == null ? notOk(NO_DATA, now, 200) : json(reply);
  }

  private Reply search(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    String needle = Replies.text(payload.get("stext")).toLowerCase(Locale.ROOT);
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (Map<String, @Nullable Object> row : state.instruments.values()) {
      if (Replies.text(row.get("tsym")).toLowerCase(Locale.ROOT).contains(needle)) {
        rows.add(row);
      }
    }
    if (rows.isEmpty()) {
      return notOk("No Data :   ", now, 404); // documented: no match is HTTP 404
    }
    return json(Replies.searchScrip(rows));
  }

  private Reply securityInfo(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    Map<String, @Nullable Object> row =
        state.instrument(Replies.text(payload.get("exch")), Replies.text(payload.get("token")));
    if (row == null) {
      return notOk("Invalid Input :  Invalid Scrip token/exch", now, 400);
    }
    return json(Replies.securityInfo(row, now));
  }

  /** {@code cnt} strikes below the mid strike and {@code cnt} at or above it, CE and PE. */
  private Reply optionChain(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    String exchange = Replies.text(payload.get("exch"));
    BigDecimal mid = Replies.toDecimal(Replies.text(payload.get("strprc")));
    String countText = Replies.text(payload.get("cnt")).strip();
    if (mid == null || !INTEGER.matcher(countText).matches()) {
      return notOk("Invalid Input : strprc and cnt must be numbers", now, 200);
    }
    int count;
    try {
      count = Math.max(Integer.parseInt(countText), 0);
    } catch (NumberFormatException e) {
      return notOk("Invalid Input : strprc and cnt must be numbers", now, 200);
    }
    Map<String, @Nullable Object> anchor =
        state.findInstrument(exchange, Replies.text(payload.get("tsym")));
    if (anchor == null) {
      return notOk(NO_DATA, now, 200);
    }
    List<Map.Entry<BigDecimal, Map<String, @Nullable Object>>> options = new ArrayList<>();
    TreeSet<BigDecimal> strikes = new TreeSet<>();
    for (Map<String, @Nullable Object> row : state.instruments.values()) {
      BigDecimal strike = Replies.toDecimal(row.get("strprc"));
      Object type = row.get("optt");
      if (exchange.equals(row.get("exch"))
          && strike != null
          && ("CE".equals(type) || "PE".equals(type))
          && java.util.Objects.equals(row.get("symname"), anchor.get("symname"))
          && java.util.Objects.equals(row.get("exd"), anchor.get("exd"))) {
        BigDecimal normal = strike.stripTrailingZeros();
        options.add(Map.entry(normal, row));
        strikes.add(normal);
      }
    }
    List<BigDecimal> below = new ArrayList<>(strikes.headSet(mid.stripTrailingZeros(), false));
    List<BigDecimal> above = new ArrayList<>(strikes.tailSet(mid.stripTrailingZeros(), true));
    TreeSet<BigDecimal> chosen = new TreeSet<>();
    chosen.addAll(below.subList(Math.max(below.size() - count, 0), below.size()));
    chosen.addAll(above.subList(0, Math.min(count, above.size())));
    List<Map<String, @Nullable Object>> picked =
        options.stream()
            .filter(e -> chosen.contains(e.getKey()))
            .sorted(
                Comparator
                    .<Map.Entry<BigDecimal, Map<String, @Nullable Object>>, BigDecimal>comparing(
                        Map.Entry::getKey)
                    .thenComparing(e -> Replies.text(e.getValue().get("optt"))))
            .map(e -> (Map<String, @Nullable Object>) new LinkedHashMap<>(e.getValue()))
            .toList();
    return picked.isEmpty() ? notOk(NO_DATA, now, 200) : json(Replies.optionChain(picked));
  }

  /** A range bound in epoch seconds ({@code null} when absent or blank). */
  private static @Nullable Long bound(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    String raw = Replies.text(value).strip();
    if (raw.isEmpty()) {
      return null;
    }
    if (!INTEGER.matcher(raw).matches()) {
      throw new IllegalArgumentException("not a whole number");
    }
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not a whole number", e);
    }
  }

  /** A candle's {@code ssboe} in epoch seconds, or {@code null} when it has none (blank or 0). */
  private static @Nullable Long candleEpoch(Map<String, @Nullable Object> row) {
    String raw = Replies.text(row.get("ssboe")).strip();
    BigDecimal number = Replies.toDecimal(raw.isEmpty() ? "0" : raw);
    long at = number == null ? 0 : number.setScale(0, RoundingMode.DOWN).longValue();
    return at == 0 ? null : at;
  }

  /** The day of a daily candle (its {@code ssboe} is 00:00 UTC of that day), or {@code null}. */
  private static @Nullable Long candleDay(Map<String, @Nullable Object> row) {
    Long at = candleEpoch(row);
    return at == null ? null : Math.floorDiv(at, DAY_SECONDS);
  }

  /**
   * The rows whose moment is within {@code first}..{@code last} (both included; {@code null} is
   * open), newest first; rows without a time are kept, after the others, in order.
   */
  private static List<Map<String, @Nullable Object>> newestFirst(
      List<Map<String, @Nullable Object>> rows,
      @Nullable Long first,
      @Nullable Long last,
      Function<Map<String, @Nullable Object>, @Nullable Long> moment) {
    TreeMap<Long, List<Map<String, @Nullable Object>>> timed =
        new TreeMap<>(Comparator.reverseOrder());
    List<Map<String, @Nullable Object>> untimed = new ArrayList<>();
    for (Map<String, @Nullable Object> row : rows) {
      Long at = moment.apply(row);
      if (at == null) {
        untimed.add(row);
      } else if ((first == null || at >= first) && (last == null || at <= last)) {
        timed.computeIfAbsent(at, k -> new ArrayList<>()).add(row); // equal times keep order
      }
    }
    List<Map<String, @Nullable Object>> out = new ArrayList<>();
    timed.values().forEach(out::addAll);
    out.addAll(untimed);
    return out;
  }

  /** The candles from {@code st} to {@code et} (both included; all when absent), newest first. */
  private Reply tpSeries(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    Long start;
    Long end;
    try {
      start = bound(payload.get("st"));
      end = bound(payload.get("et"));
    } catch (IllegalArgumentException e) {
      return notOk("Invalid Input : st and et must be epoch seconds", now, 200);
    }
    List<Map<String, @Nullable Object>> rows = new ArrayList<>();
    for (Map<String, @Nullable Object> candle :
        state.candles(Replies.text(payload.get("exch")), Replies.text(payload.get("token")))) {
      rows.add(Replies.candleRow(candle));
    }
    return rows(newestFirst(rows, start, end, RestRoutes::candleEpoch), now);
  }

  /** The daily candles of the IST days {@code from} to {@code to} (both included). */
  private Reply eod(Map<String, @Nullable Object> payload, OffsetDateTime now) {
    Long start;
    Long end;
    try {
      start = bound(payload.get("from"));
      end = bound(payload.get("to"));
    } catch (IllegalArgumentException e) {
      return notOk("Invalid Input : from and to must be epoch seconds", now, 200);
    }
    String sym = Replies.text(payload.get("sym"));
    int colon = sym.indexOf(':');
    String exchange = colon < 0 ? sym : sym.substring(0, colon);
    String symbol = colon < 0 ? "" : sym.substring(colon + 1);
    Map<String, @Nullable Object> instrument = state.findInstrument(exchange, symbol);
    if (instrument == null) {
      return json(List.of()); // documented: no data is an empty list
    }
    List<Map<String, @Nullable Object>> records = new ArrayList<>();
    for (Map<String, @Nullable Object> candle :
        state.candles(exchange, Replies.text(instrument.get("token")))) {
      records.add(Replies.eodRecord(candle));
    }
    Long first = start == null ? null : Math.floorDiv(start + IST_SECONDS, DAY_SECONDS);
    Long last = end == null ? null : Math.floorDiv(end + IST_SECONDS, DAY_SECONDS);
    List<String> encoded = new ArrayList<>();
    for (Map<String, @Nullable Object> record :
        newestFirst(records, first, last, RestRoutes::candleDay)) {
      encoded.add(JsonWriter.write(record));
    }
    return json(encoded);
  }

  // ------------------------------------------------------------------ script master

  private static String csvCell(String value) {
    if (value.indexOf('"') >= 0
        || value.indexOf(',') >= 0
        || value.indexOf('\r') >= 0
        || value.indexOf('\n') >= 0) {
      return '"' + value.replace("\"", "\"\"") + '"';
    }
    return value;
  }

  private Reply scriptMaster(String code) {
    if (Exchange.values().stream().noneMatch(e -> e.wire().equals(code))) {
      return notFound();
    }
    StringBuilder text = new StringBuilder();
    List<String> header = new ArrayList<>();
    for (Map.Entry<String, String> column : COLUMNS) {
      header.add(
          code.equals("BFO") && column.getKey().equals("StrikePrice") ? "Strike" : column.getKey());
    }
    text.append(String.join(",", header)).append('\n');
    synchronized (state) {
      for (Map<String, @Nullable Object> row : state.instruments.values()) {
        if (!code.equals(row.get("exch"))) {
          continue;
        }
        List<String> cells = new ArrayList<>();
        for (Map.Entry<String, String> column : COLUMNS) {
          cells.add(csvCell(Replies.text(row.get(column.getValue()))));
        }
        text.append(String.join(",", cells)).append('\n');
      }
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry(code + "_symbols.txt"));
      zip.write(text.toString().getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new Reply(200, Map.of("Content-Type", List.of("application/zip")), bytes.toByteArray());
  }

  // ------------------------------------------------------------------ decoding

  /** The {@code jData} JSON object of a form body, or {@code null} when there is none. */
  @SuppressWarnings("unchecked")
  static @Nullable Map<String, @Nullable Object> decode(byte[] content) {
    String text = utf8(content);
    if (text == null) {
      return null;
    }
    for (String part : text.split("&", -1)) {
      if (!part.startsWith("jData=")) {
        continue;
      }
      String json = percentDecode(part.substring("jData=".length()));
      if (json == null) {
        return null;
      }
      try {
        Object data = JsonReader.parse(json);
        return data instanceof Map<?, ?> ? (Map<String, @Nullable Object>) data : null;
      } catch (JsonParseException e) {
        return null;
      }
    }
    return null;
  }

  private static @Nullable String utf8(byte[] bytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** {@code %XX} escapes decoded as UTF-8 bytes; {@code null} for a bad escape or bad UTF-8. */
  private static @Nullable String percentDecode(String text) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '%') {
        if (i + 2 >= text.length()) {
          return null;
        }
        int high = Character.digit(text.charAt(i + 1), 16);
        int low = Character.digit(text.charAt(i + 2), 16);
        if (high < 0 || low < 0) {
          return null;
        }
        out.write(high * 16 + low);
        i += 2;
      } else {
        int end = Character.isHighSurrogate(c) && i + 1 < text.length() ? i + 2 : i + 1;
        byte[] encoded = text.substring(i, end).getBytes(StandardCharsets.UTF_8);
        out.write(encoded, 0, encoded.length);
        i = end - 1;
      }
    }
    return utf8(out.toByteArray());
  }
}
