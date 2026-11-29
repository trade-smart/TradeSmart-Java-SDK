package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.HoldingsParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code read_payloads.json} (§2.3, §7.3): each read method's endpoint and exact body bytes, or the
 * {@link RequestValidationException} with its wire keys and nothing sent, on both clients through
 * the in-memory transport. Each vector {@code input.call} maps to a lambda on the client ({@link
 * #SYNC}, {@link #ASYNC}); an argument Java cannot express goes through {@link Skips}.
 */
class ReadPayloadsVectorsTest {

  private static final String FILE = "read_payloads.json";

  /** The vectors' uid. */
  private static final String CLIENT_ID = "TEST123";

  /** The reply does not matter for the payload: a "no data" answer. */
  private static final String NO_DATA =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"Error Occurred : 5 \\\"no data\\\"\"}";

  /** Which client runs a case. */
  enum Client {
    SYNC,
    ASYNC
  }

  /** An argument Java cannot write (conformance README "Inexpressible cases"). */
  private static final class Inexpressible extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private static final Map<String, BiFunction<TradeSmart, Map<?, ?>, Object>> SYNC =
      Map.ofEntries(
          Map.entry("profile", (c, a) -> c.profile()),
          Map.entry("margins", (c, a) -> c.margins()),
          Map.entry("positions", (c, a) -> c.positions()),
          Map.entry(
              "holdings",
              (c, a) -> a.containsKey("product") ? c.holdings(holdings(a)) : c.holdings()),
          Map.entry("orders", (c, a) -> c.orders()),
          Map.entry("order_history", (c, a) -> c.orderHistory(text(a, "order_id"))),
          Map.entry("trades", (c, a) -> c.trades()),
          Map.entry("search_instruments", (c, a) -> c.searchInstruments(text(a, "text"))),
          Map.entry("quote", (c, a) -> c.quote(text(a, "exchange"), text(a, "token"))),
          Map.entry(
              "security_info", (c, a) -> c.securityInfo(text(a, "exchange"), text(a, "token"))),
          Map.entry(
              "option_chain",
              (c, a) ->
                  c.optionChain(
                      text(a, "exchange"),
                      text(a, "tradingsymbol"),
                      text(a, "strike_price"),
                      integer(a, "count"))),
          Map.entry(
              "historical_data",
              (c, a) -> c.historicalData(text(a, "exchange"), text(a, "token"), series(a))),
          Map.entry(
              "daily_history",
              (c, a) ->
                  c.dailyHistory(
                      text(a, "exchange"),
                      text(a, "tradingsymbol"),
                      time(a.get("from_date")),
                      time(a.get("to_date")))),
          Map.entry("pending_gtts", (c, a) -> c.pendingGtts()),
          Map.entry("triggered_gtts", (c, a) -> c.triggeredGtts()),
          Map.entry("gtt_alert_types", (c, a) -> c.gttAlertTypes()));

  private static final Map<String, BiFunction<AsyncTradeSmart, Map<?, ?>, CompletableFuture<?>>>
      ASYNC =
          Map.ofEntries(
              Map.entry("profile", (c, a) -> c.profile()),
              Map.entry("margins", (c, a) -> c.margins()),
              Map.entry("positions", (c, a) -> c.positions()),
              Map.entry(
                  "holdings",
                  (c, a) -> a.containsKey("product") ? c.holdings(holdings(a)) : c.holdings()),
              Map.entry("orders", (c, a) -> c.orders()),
              Map.entry("order_history", (c, a) -> c.orderHistory(text(a, "order_id"))),
              Map.entry("trades", (c, a) -> c.trades()),
              Map.entry("search_instruments", (c, a) -> c.searchInstruments(text(a, "text"))),
              Map.entry("quote", (c, a) -> c.quote(text(a, "exchange"), text(a, "token"))),
              Map.entry(
                  "security_info", (c, a) -> c.securityInfo(text(a, "exchange"), text(a, "token"))),
              Map.entry(
                  "option_chain",
                  (c, a) ->
                      c.optionChain(
                          text(a, "exchange"),
                          text(a, "tradingsymbol"),
                          text(a, "strike_price"),
                          integer(a, "count"))),
              Map.entry(
                  "historical_data",
                  (c, a) -> c.historicalData(text(a, "exchange"), text(a, "token"), series(a))),
              Map.entry(
                  "daily_history",
                  (c, a) ->
                      c.dailyHistory(
                          text(a, "exchange"),
                          text(a, "tradingsymbol"),
                          time(a.get("from_date")),
                          time(a.get("to_date")))),
              Map.entry("pending_gtts", (c, a) -> c.pendingGtts()),
              Map.entry("triggered_gtts", (c, a) -> c.triggeredGtts()),
              Map.entry("gtt_alert_types", (c, a) -> c.gttAlertTypes()));

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load(FILE).cases()) {
      for (Client client : Client.values()) {
        out.add(Arguments.of(c.name(), client, c));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("cases")
  void vector(String name, Client client, VectorFiles.VectorCase c) throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String call = (String) input.get("call");
    Map<?, ?> args = (Map<?, ?>) input.get("arguments");
    assertThat(SYNC).as("a mapping for %s", call).containsKey(call);
    assertThat(ASYNC).as("an async mapping for %s", call).containsKey(call);

    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(NO_DATA));
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    @Nullable Throwable error;
    try {
      if (client == Client.SYNC) {
        try (TradeSmart ts = TestClients.sync(CLIENT_ID, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.syncError(() -> SYNC.get(call).apply(ts, args));
        }
      } else {
        try (AsyncTradeSmart ts = TestClients.async(CLIENT_ID, options, h.wiring())) {
          error = OutcomeWordsVectorsTest.asyncError(ASYNC.get(call).apply(ts, args));
        }
      }
    } catch (Inexpressible e) {
      error = e; // thrown while the async call's arguments were built
    }
    if (error instanceof Inexpressible) {
      assertThat(h.transport.calls()).isZero();
      Skips.skip(FILE, name);
      return;
    }

    if (expected.containsKey("error")) {
      assertThat(expected.get("error")).isEqualTo("RequestValidationError");
      assertThat(error).isInstanceOf(RequestValidationException.class);
      List<String> fields = new ArrayList<>();
      for (RequestValidationException.FieldError e :
          ((RequestValidationException) error).errors()) {
        e.loc().forEach(part -> fields.add(String.valueOf(part)));
      }
      fields.sort(null);
      assertThat(fields).isEqualTo(expected.get("fields"));
      assertThat(h.transport.calls()).as("nothing sent").isZero();
      return;
    }
    assertThat(h.transport.count()).as("one request").isEqualTo(1);
    String path = h.transport.requests().get(0).uri().getPath();
    assertThat(path).endsWith("/" + expected.get("endpoint"));
    assertThat(path.substring(path.lastIndexOf('/') + 1)).isEqualTo(expected.get("endpoint"));
    assertThat(h.transport.body(0)).isEqualTo(expected.get("body"));
  }

  // ------------------------------------------------------------------ arguments

  /** A string argument; an integer for a string parameter cannot be written in Java. */
  private static String text(Map<?, ?> args, String key) {
    Object value = args.get(key);
    if (value instanceof String s) {
      return s;
    }
    throw new Inexpressible();
  }

  private static int integer(Map<?, ?> args, String key) {
    return Integer.parseInt(((JsonNumber) args.get(key)).text());
  }

  private static HoldingsParams holdings(Map<?, ?> args) {
    return HoldingsParams.builder().product(text(args, "product")).build();
  }

  private static HistoricalDataParams series(Map<?, ?> args) {
    HistoricalDataParams.Builder b = HistoricalDataParams.builder();
    if (args.containsKey("from_date")) {
      b.from(time(args.get("from_date")));
    }
    if (args.containsKey("to_date")) {
      b.to(time(args.get("to_date")));
    }
    if (args.containsKey("interval")) {
      b.interval(integer(args, "interval"));
    }
    return b.build();
  }

  /**
   * A vector time: {@code {"datetime"}} (an offset-less one is Java's naive {@code LocalDateTime}),
   * {@code {"date"}} or integer epoch seconds; a float or text time cannot be written.
   */
  private static TimeInput time(@Nullable Object value) {
    if (value instanceof Map<?, ?> map && map.get("datetime") instanceof String text) {
      try {
        return TimeInput.of(OffsetDateTime.parse(text));
      } catch (DateTimeParseException e) {
        return TimeInput.of(LocalDateTime.parse(text));
      }
    }
    if (value instanceof Map<?, ?> map && map.get("date") instanceof String text) {
      return TimeInput.of(LocalDate.parse(text));
    }
    if (value instanceof JsonNumber number && number.text().matches("-?\\d+")) {
      return TimeInput.ofEpochSecond(Long.parseLong(number.text()));
    }
    throw new Inexpressible();
  }
}
