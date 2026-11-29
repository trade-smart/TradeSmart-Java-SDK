package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.analytics.BuildupReading;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.MaxPain;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Buildup;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.greeks.Greeks;
import in.tradesmartonline.sdk.greeks.OptionGreeks;
import in.tradesmartonline.sdk.greeks.OptionPricing;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.params.OptionGreeksParams;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.SleeperTimer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code optionGreeks}, {@code optionChainSnapshot} and {@code buildup} on both clients
 * (sdk-behaviour.md §10.7, §11.3, §11.4): the checks before any request, the calls made and their
 * order, the contract-specific quote failures, and the async fan-out (at most 10 quotes in flight;
 * a fatal error cancels the rest first).
 */
@Timeout(60)
class DerivedTest {

  /** 2026-11-20 10:00 IST. */
  private static final Instant NOW = Instant.parse("2026-11-20T04:30:00Z");

  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");
  private static final Map<String, List<String>> LAST_MODIFIED =
      Map.of("Last-Modified", List.of("Fri, 20 Nov 2026 01:30:00 GMT"));

  /** A synthetic NFO script master: two NIFTY futures, options of three expiries, BANKNIFTY. */
  private static final String SCRIPT_MASTER =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,StrikePrice,"
          + "TickSize,\n"
          + "NFO,35001,65,NIFTY,NIFTY26NOV24000CE,24-NOV-2026,OPTIDX,CE,24000,0.05,\n"
          + "NFO,35002,65,NIFTY,NIFTY26NOV24000PE,24-NOV-2026,OPTIDX,PE,24000,0.05,\n"
          + "NFO,35003,65,NIFTY,NIFTY26NOV19500CE,19-NOV-2026,OPTIDX,CE,19500,0.05,\n"
          + "NFO,35010,65,NIFTY,NIFTY26NOVFUT,24-NOV-2026,FUTIDX,XX,-1,0.10,\n"
          + "NFO,35020,65,NIFTY,NIFTY26DECFUT,29-DEC-2026,FUTIDX,XX,-1,0.10,\n"
          + "NFO,36001,30,BANKNIFTY,BANKNIFTY26NOV50000CE,24-NOV-2026,OPTIDX,CE,50000,0.05,\n"
          + "NFO,36010,30,BANKNIFTY,BANKNIFTY26DECFUT,29-DEC-2026,FUTIDX,XX,-1,0.10,\n";

  private static final String NOT_OK_200 =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"synthetic contract error\"}";
  private static final String SESSION_EXPIRED =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"Session Expired :  Invalid Session Key\"}";

  @TempDir Path dir;

  private final Harness h = new Harness();
  private final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void closeClients() throws Exception {
    for (AutoCloseable c : open) {
      c.close();
    }
  }

  // ------------------------------------------------------------------ set-up

  private TradeSmart.Options options() {
    return TradeSmart.Options.builder()
        .accessToken("synthetic-token")
        .config(ClientConfig.builder().instrumentsDir(dir.toString()).build())
        .build();
  }

  private TradeSmart sync() {
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    TradeSmart client = TestClients.sync("TEST123", options(), h.wiring());
    open.add(client);
    return client;
  }

  private AsyncTradeSmart async() {
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    AsyncTradeSmart client = TestClients.async("TEST123", options(), h.wiring());
    open.add(client);
    return client;
  }

  /** An async client on {@code transport} (the by-token one below). */
  private AsyncTradeSmart async(Transport transport) {
    MutableClock limiter = new MutableClock();
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
                transport,
                Clock.fixed(NOW, ZoneOffset.UTC),
                limiter,
                new FakeSleeper(limiter),
                SdkLog.of("tradesmart.orders"),
                SdkLog.of("tradesmart.transport"),
                SdkLog.of("tradesmart"))
            .withTimer(new SleeperTimer(new FakeSleeper(limiter)));
    AsyncTradeSmart client = TestClients.async("TEST123", options(), wiring);
    open.add(client);
    return client;
  }

  private static String fixture(String name) throws IOException {
    return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
  }

  private static InMemoryTransport.Reply scriptMaster() throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry("NFO_symbols.txt"));
      zip.write(SCRIPT_MASTER.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return InMemoryTransport.binary(200, out.toByteArray(), LAST_MODIFIED);
  }

  private static InMemoryTransport.Reply quote(String token, String lp) {
    return InMemoryTransport.ok(quoteBody(token, lp));
  }

  private static String quoteBody(String token, String lp) {
    return "{\"stat\":\"Ok\",\"exch\":\"NFO\",\"token\":\""
        + token
        + "\",\"lp\":\""
        + lp
        + "\",\"c\":\"100.00\",\"oi\":\"1000\",\"v\":\"50\"}";
  }

  /** The endpoint names the in-memory transport saw, in order (the script master as zip). */
  private List<String> endpoints() {
    List<String> out = new ArrayList<>();
    for (PreparedRequest request : h.transport.requests()) {
      out.add(endpoint(request));
    }
    return out;
  }

  private static String endpoint(PreparedRequest request) {
    String path = request.uri().getPath();
    return path.endsWith(".zip") ? "zip" : path.substring(path.lastIndexOf('/') + 1);
  }

  /** The decoded {@code jData} of request {@code index}. */
  private String jdata(int index) {
    return decoded(h.transport.body(index));
  }

  private static String decoded(String body) {
    return URLDecoder.decode(body, StandardCharsets.UTF_8);
  }

  private static final Pattern TOKEN = Pattern.compile("\"token\":\"([^\"]*)\"");

  private static String tokenOf(String body) {
    Matcher m = TOKEN.matcher(decoded(body));
    return m.find() ? m.group(1) : "";
  }

  private static <T> T join(CompletableFuture<T> future) throws Exception {
    return future.get(20, TimeUnit.SECONDS);
  }

  private static Throwable failure(CompletableFuture<?> future) {
    try {
      future.get(20, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      return e.getCause();
    } catch (Exception e) {
      throw new AssertionError("the future did not fail", e);
    }
    throw new AssertionError("the future did not fail");
  }

  private static double years(OffsetDateTime expiry) {
    return (expiry.toEpochSecond() - NOW.getEpochSecond()) / (365.0 * 86400);
  }

  // ------------------------------------------------------------------ optionGreeks: step 0

  @Test
  void aNonFiniteRateOrDividendYieldIsRefusedBeforeAnyRequestOnBothClients() {
    TradeSmart client = sync();
    assertThatThrownBy(
            () ->
                client.optionGreeks(
                    "NFO",
                    "NIFTY26NOV24000CE",
                    OptionGreeksParams.builder().rate(Double.NaN).optionPrice("12x.5").build()))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate must be a finite number, got NaN");
    assertThatThrownBy(
            () ->
                client.optionGreeks(
                    Exchange.NFO,
                    "NIFTY26NOV24000CE",
                    OptionGreeksParams.builder().dividendYield(Double.POSITIVE_INFINITY).build()))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("dividendYield must be a finite number, got Infinity");
    assertThat(
            failure(
                async()
                    .optionGreeks(
                        "NFO",
                        "NIFTY26NOV24000CE",
                        OptionGreeksParams.builder().rate(Double.NaN).build())))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate must be a finite number, got NaN");
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void priceTextThatIsNotADecimalIsRefusedNamingTheParameterBeforeAnyRequest() {
    TradeSmart client = sync();
    Map<String, OptionGreeksParams> cases =
        Map.of(
            "optionPrice", OptionGreeksParams.builder().optionPrice("12x.5").build(),
            "underlyingPrice", OptionGreeksParams.builder().underlyingPrice("NaN").build(),
            "spotPrice", OptionGreeksParams.builder().spotPrice("1_000").build());
    for (Map.Entry<String, OptionGreeksParams> c : cases.entrySet()) {
      assertThatThrownBy(() -> client.optionGreeks("NFO", "NIFTY26NOV24000CE", c.getValue()))
          .as(c.getKey())
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage(
              c.getKey() + " must be a finite number, got text that is not a decimal number");
    }
    // The prices in order: optionPrice is named before a bad spotPrice.
    assertThatThrownBy(
            () ->
                client.optionGreeks(
                    "NFO",
                    "NIFTY26NOV24000CE",
                    OptionGreeksParams.builder().spotPrice("bad").optionPrice("worse").build()))
        .hasMessageStartingWith("optionPrice must be a finite number");
    assertThat(
            failure(
                async()
                    .optionGreeks(
                        "NFO",
                        "NIFTY26NOV24000CE",
                        OptionGreeksParams.builder().optionPrice("12x.5").build())))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("optionPrice must be a finite number");
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void spotAndUnderlyingPricesTogetherAreRefusedWithNothingSent() {
    assertThatThrownBy(
            () ->
                sync()
                    .optionGreeks(
                        "NFO",
                        "NIFTY26NOV24000CE",
                        OptionGreeksParams.builder()
                            .spotPrice(24000)
                            .underlyingPrice(new BigDecimal("24100"))
                            .build()))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "pass spotPrice (Black-Scholes-Merton) or underlyingPrice (Black-76), not both");
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void aMalformedExpiryTimeIsRefusedBeforeAnyRequestOnBothClients() {
    TradeSmart client = sync();
    for (String bad : List.of("17:60", "24:00", "5pm", "17:00:00.5", " 17:00", "1700", "")) {
      assertThatThrownBy(
              () ->
                  client.optionGreeks(
                      "NFO",
                      "NIFTY26NOV24000CE",
                      OptionGreeksParams.builder().expiryTime(bad).build()))
          .as(bad)
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("expiryTime must be HH:MM[:SS] in IST");
    }
    assertThat(
            failure(
                async()
                    .optionGreeks(
                        Exchange.NFO,
                        "NIFTY26NOV24000CE",
                        OptionGreeksParams.builder().expiryTime("25:00").build())))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("expiryTime must be HH:MM[:SS] in IST");
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void anUnknownExchangeIsRefusedWithNothingSent() {
    assertThatThrownBy(() -> sync().optionGreeks("XYZ", "NIFTY26NOV24000CE"))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("unknown exchange");
    assertThatThrownBy(() -> sync().optionGreeks(Exchange.of("XYZ"), "NIFTY26NOV24000CE"))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void anOptionNotInTheScriptMasterIsRefusedAfterTheDownloadOnly() throws IOException {
    h.transport.reply(scriptMaster());
    assertThatThrownBy(() -> sync().optionGreeks("NFO", "NIFTY26NOV99999CE"))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("option contract not found in the script master");
    assertThat(endpoints()).containsExactly("zip");
  }

  // ------------------------------------------------------------------ optionGreeks: the flow

  @Test
  void black76OnTheSameExpiryFutureQuotesTheFutureThenTheOption() throws IOException {
    h.transport.reply(scriptMaster(), quote("35010", "24100.00"), quote("35001", "150.00"));
    OptionGreeks g = sync().optionGreeks("nfo", "nifty26nov24000ce");

    assertThat(endpoints()).containsExactly("zip", "GetQuotes", "GetQuotes");
    assertThat(jdata(1)).contains("\"exch\":\"NFO\"", "\"token\":\"35010\"");
    assertThat(jdata(2)).contains("\"token\":\"35001\"");
    OffsetDateTime expiry = OffsetDateTime.of(2026, 11, 24, 15, 30, 0, 0, IST);
    Greeks expected =
        OptionPricing.greeksFromPrice(
            150.0, 24100.0, 24000.0, years(expiry), 0.065, "CE", "black76", 0.0, 0.05);
    assertThat(g)
        .isEqualTo(
            new OptionGreeks(
                expected.price(),
                expected.iv(),
                expected.delta(),
                expected.gamma(),
                expected.theta(),
                expected.vega(),
                expected.rho(),
                expected.status(),
                expected.yearsToExpiry(),
                "NIFTY26NOV24000CE",
                150.0,
                "NIFTY26NOVFUT",
                24100.0,
                24100.0,
                true,
                "black76",
                0.065,
                0.0,
                expiry,
                OffsetDateTime.ofInstant(NOW, IST)));
    assertThat(g.status()).isEqualTo("ok");
    assertThat(g.expiry().getOffset()).isEqualTo(IST);
    assertThat(g.calculatedAt().getOffset()).isEqualTo(IST);
  }

  @Test
  void aLaterFutureIsCarriedToTheOptionsExpiryWithTheDividendYield() throws IOException {
    h.transport.reply(scriptMaster(), quote("36010", "50500.00"), quote("36001", "400.00"));
    OptionGreeks g =
        sync()
            .optionGreeks(
                Exchange.NFO,
                "BANKNIFTY26NOV50000CE",
                OptionGreeksParams.builder().rate(0.07).dividendYield(0.01).build());

    OffsetDateTime expiry = OffsetDateTime.of(2026, 11, 24, 15, 30, 0, 0, IST);
    OffsetDateTime futureExpiry = OffsetDateTime.of(2026, 12, 29, 15, 30, 0, 0, IST);
    double forward = 50500.0 * Math.exp(-(0.07 - 0.01) * (years(futureExpiry) - years(expiry)));
    assertThat(g.underlyingTradingsymbol()).isEqualTo("BANKNIFTY26DECFUT");
    assertThat(g.sameExpiryFuture()).isFalse();
    assertThat(g.underlyingPrice()).isEqualTo(50500.0);
    assertThat(g.forward()).isEqualTo(forward);
    assertThat(g.rate()).isEqualTo(0.07);
    assertThat(g.dividendYield()).isEqualTo(0.01);
    Greeks expected =
        OptionPricing.greeksFromPrice(
            400.0, forward, 50000.0, years(expiry), 0.07, "CE", "black76", 0.01, 0.05);
    assertThat(g.iv()).isEqualTo(expected.iv());
    assertThat(g.delta()).isEqualTo(expected.delta());
  }

  @Test
  void aGivenOptionPriceSkipsTheOptionQuote() throws IOException {
    h.transport.reply(scriptMaster(), quote("35010", "24100.00"));
    OptionGreeks g =
        sync()
            .optionGreeks(
                "NFO",
                "NIFTY26NOV24000CE",
                OptionGreeksParams.builder().optionPrice("150.00").build());
    assertThat(endpoints()).containsExactly("zip", "GetQuotes");
    assertThat(jdata(1)).contains("\"token\":\"35010\"");
    assertThat(g.optionPrice()).isEqualTo(150.0);
    assertThat(g.underlyingPrice()).isEqualTo(24100.0);
  }

  @Test
  void aGivenUnderlyingPriceIsTheForwardAndNoFutureIsSelected() throws IOException {
    h.transport.reply(scriptMaster(), quote("35001", "150.00"));
    OptionGreeks g =
        sync()
            .optionGreeks(
                "NFO",
                "NIFTY26NOV24000CE",
                OptionGreeksParams.builder().underlyingPrice(24100L).build());
    assertThat(endpoints()).containsExactly("zip", "GetQuotes");
    assertThat(jdata(1)).contains("\"token\":\"35001\"");
    assertThat(g.model()).isEqualTo("black76");
    assertThat(g.forward()).isEqualTo(24100.0);
    assertThat(g.underlyingTradingsymbol()).isNull();
    assertThat(g.sameExpiryFuture()).isNull();
  }

  @Test
  void aGivenSpotPriceSelectsBlackScholesWithNoForward() throws IOException {
    h.transport.reply(scriptMaster(), quote("35001", "150.00"));
    OptionGreeks g =
        sync()
            .optionGreeks(
                "NFO",
                "NIFTY26NOV24000CE",
                OptionGreeksParams.builder().spotPrice(24050.5).dividendYield(0.012).build());
    assertThat(endpoints()).containsExactly("zip", "GetQuotes");
    OffsetDateTime expiry = OffsetDateTime.of(2026, 11, 24, 15, 30, 0, 0, IST);
    Greeks expected =
        OptionPricing.greeksFromPrice(
            150.0, 24050.5, 24000.0, years(expiry), 0.065, "CE", "bsm", 0.012, 0.05);
    assertThat(g.model()).isEqualTo("bsm");
    assertThat(g.forward()).isNull();
    assertThat(g.underlyingPrice()).isEqualTo(24050.5);
    assertThat(g.iv()).isEqualTo(expected.iv());
    assertThat(g.theta()).isEqualTo(expected.theta());
  }

  @Test
  void bothPricesGivenMeanNoQuoteAtAll() throws IOException {
    h.transport.reply(scriptMaster());
    OptionGreeks g =
        sync()
            .optionGreeks(
                "NFO",
                "NIFTY26NOV24000PE",
                OptionGreeksParams.builder()
                    .optionPrice(90)
                    .underlyingPrice(new BigDecimal("24100.00"))
                    .build());
    assertThat(endpoints()).containsExactly("zip");
    assertThat(g.optionPrice()).isEqualTo(90.0);
    assertThat(g.status()).isEqualTo("ok");
  }

  @Test
  void aNonFinitePriceCountsAsNoPriceAndIsNotQuoted() throws IOException {
    h.transport.reply(scriptMaster());
    OptionGreeks g =
        sync()
            .optionGreeks(
                "NFO",
                "NIFTY26NOV24000CE",
                OptionGreeksParams.builder()
                    .optionPrice(Double.NaN)
                    .underlyingPrice(24100.0)
                    .build());
    assertThat(endpoints()).containsExactly("zip");
    assertThat(g.status()).isEqualTo("no_price");
    assertThat(g.optionPrice()).isNull();
    assertThat(g.iv()).isNull();
  }

  @Test
  void aQuoteWithNoLastPriceGivesNoPrice() throws IOException {
    h.transport.reply(
        scriptMaster(),
        InMemoryTransport.ok("{\"stat\":\"Ok\",\"exch\":\"NFO\",\"token\":\"35010\"}"),
        quote("35001", "150.00"));
    OptionGreeks g = sync().optionGreeks("NFO", "NIFTY26NOV24000CE");
    assertThat(endpoints()).containsExactly("zip", "GetQuotes", "GetQuotes");
    assertThat(g.status()).isEqualTo("no_price");
    assertThat(g.underlyingPrice()).isNull();
    assertThat(g.forward()).isNull();
  }

  @Test
  void anExpiredOptionIsNotQuotedAndUsesTheFuture() throws IOException {
    h.transport.reply(scriptMaster(), quote("35010", "24100.00"));
    OptionGreeks g = sync().optionGreeks("NFO", "NIFTY26NOV19500CE");
    assertThat(endpoints()).containsExactly("zip", "GetQuotes");
    assertThat(jdata(1)).contains("\"token\":\"35010\"");
    assertThat(g.status()).isEqualTo("expired");
    assertThat(g.optionPrice()).isNull();
    // The later future is carried back to the (past) option expiry, as the reference does; the
    // expired price is the intrinsic value on that forward.
    double optionYears = years(OffsetDateTime.of(2026, 11, 19, 15, 30, 0, 0, IST));
    double futureYears = years(OffsetDateTime.of(2026, 11, 24, 15, 30, 0, 0, IST));
    double forward = 24100.0 * Math.exp(-0.065 * (futureYears - optionYears));
    assertThat(g.forward()).isEqualTo(forward);
    assertThat(g.price()).isEqualTo(forward - 19500.0);
    assertThat(g.yearsToExpiry()).isNegative();
    assertThat(g.sameExpiryFuture()).isFalse();
    assertThat(g.underlyingTradingsymbol()).isEqualTo("NIFTY26NOVFUT");
  }

  @Test
  void anExpiredOptionWhoseFutureQuoteFailsForThatContractHasNoPrice() throws IOException {
    InMemoryTransport.Reply[] failures = {
      InMemoryTransport.ok(NOT_OK_200), // APIException
      InMemoryTransport.status(404, NOT_OK_200), // NotFoundException
      InMemoryTransport.ok("not json") // ResponseParseException
    };
    TradeSmart client = sync();
    h.transport.reply(scriptMaster());
    for (InMemoryTransport.Reply failure : failures) {
      h.transport.reply(failure);
      OptionGreeks g = client.optionGreeks("NFO", "NIFTY26NOV19500CE");
      List<String> seen = endpoints();
      assertThat(seen).containsOnlyOnce("GetQuotes").endsWith("GetQuotes"); // the future's only
      h.transport.clearRequests();
      assertThat(g.status()).isEqualTo("no_price");
      assertThat(g.underlyingPrice()).isNull();
      assertThat(g.price()).isNull();
    }
  }

  @Test
  void anExpiredOptionWhoseFutureQuoteFailsOtherwisePropagates() throws IOException {
    h.transport.reply(scriptMaster(), InMemoryTransport.status(401, SESSION_EXPIRED));
    assertThatThrownBy(() -> sync().optionGreeks("NFO", "NIFTY26NOV19500CE"))
        .isExactlyInstanceOf(AuthenticationException.class);
  }

  @Test
  void aLiveOptionWhoseFutureQuoteFailsPropagatesEvenForThatContract() throws IOException {
    h.transport.reply(scriptMaster(), InMemoryTransport.ok(NOT_OK_200));
    assertThatThrownBy(() -> sync().optionGreeks("NFO", "NIFTY26NOV24000CE"))
        .isExactlyInstanceOf(APIException.class);
    assertThat(endpoints()).containsExactly("zip", "GetQuotes");
  }

  @Test
  void theAsyncClientGivesTheSameResult() throws Exception {
    h.transport.reply(
        scriptMaster(),
        quote("35010", "24100.00"),
        quote("35001", "150.00"),
        quote("35010", "24100.00"),
        quote("35001", "150.00"));
    AsyncTradeSmart client = async();
    OptionGreeks first = join(client.optionGreeks("NFO", "NIFTY26NOV24000CE"));
    OptionGreeks second =
        join(
            client.optionGreeks(
                Exchange.NFO, "NIFTY26NOV24000CE", OptionGreeksParams.builder().build()));
    assertThat(endpoints())
        .containsExactly("zip", "GetQuotes", "GetQuotes", "GetQuotes", "GetQuotes");
    assertThat(first).isEqualTo(second);
    assertThat(first.status()).isEqualTo("ok");
    assertThat(first.forward()).isEqualTo(24100.0);
  }

  // ------------------------------------------------------------------ optionChainSnapshot

  private static final List<String> FIXTURE_TOKENS =
      List.of("175200", "144182", "175201", "144183");

  private static String fixtureQuote(String token) {
    return switch (token) {
      case "175200" -> quoteBodyOi(token, "12.50", "100");
      case "144182" -> quoteBodyOi(token, "8.25", "300");
      case "175201" -> quoteBodyOi(token, "20.00", "200");
      case "144183" -> quoteBodyOi(token, "31.10", "500");
      default -> throw new AssertionError(token);
    };
  }

  private static String quoteBodyOi(String token, String lp, String oi) {
    return "{\"stat\":\"Ok\",\"exch\":\"NFO\",\"token\":\""
        + token
        + "\",\"lp\":\""
        + lp
        + "\",\"c\":\"10.00\",\"oi\":\""
        + oi
        + "\",\"v\":\"7\"}";
  }

  private static void assertFixtureSnapshot(OptionChainSnapshot s) {
    assertThat(s.exchange()).isEqualTo("NFO");
    assertThat(s.tradingsymbol()).isEqualTo("TCS30JUN26C2280");
    assertThat(s.fetchedAt()).isEqualTo(OffsetDateTime.ofInstant(NOW, IST));
    assertThat(s.missing()).isEmpty();
    assertThat(s.rows())
        .containsExactly(
            row("2280.00", "CE", "TCS30JUN26C2280", "175200", "12.50", "100"),
            row("2280.00", "PE", "TCS30JUN26P2280", "175201", "20.00", "200"),
            row("2300.00", "CE", "TCS30JUN26C2300", "144182", "8.25", "300"),
            row("2300.00", "PE", "TCS30JUN26P2300", "144183", "31.10", "500"));
    assertThat(s.pcr()).isEqualByComparingTo("1.75"); // (200 + 500) / (100 + 300)
    MaxPain pain = s.maxPain();
    assertThat(pain).isNotNull();
    assertThat(pain.strike()).isEqualByComparingTo("2300");
  }

  private static ChainRow row(
      String strike, String type, String symbol, String token, String lp, String oi) {
    return new ChainRow(
        new BigDecimal(strike),
        type,
        symbol,
        token,
        new BigDecimal(lp),
        new BigDecimal(oi),
        new BigDecimal("7"),
        new BigDecimal("10.00"),
        null,
        null,
        null,
        null);
  }

  @Test
  void theBlockingSnapshotIsOneOptionChainThenOneQuotePerContractInOrder() throws Exception {
    h.transport.reply(InMemoryTransport.ok(fixture("option_chain_success.json")));
    for (String token : FIXTURE_TOKENS) {
      h.transport.reply(InMemoryTransport.ok(fixtureQuote(token)));
    }
    OptionChainSnapshot s = sync().optionChainSnapshot("nfo", "TCS30JUN26C2280", "2280");

    assertThat(endpoints())
        .containsExactly("GetOptionChain", "GetQuotes", "GetQuotes", "GetQuotes", "GetQuotes");
    assertThat(jdata(0))
        .contains(
            "\"exch\":\"NFO\"",
            "\"tsym\":\"TCS30JUN26C2280\"",
            "\"strprc\":\"2280\"",
            "\"cnt\":\"25\"");
    for (int i = 0; i < FIXTURE_TOKENS.size(); i++) {
      assertThat(jdata(i + 1)).contains("\"token\":\"" + FIXTURE_TOKENS.get(i) + "\"");
    }
    assertFixtureSnapshot(s);
  }

  @Test
  void theCountIsSentAndTheStrikeIsSentAsGiven() throws Exception {
    String empty = "{\"stat\":\"Ok\",\"values\":[]}";
    h.transport.reply(InMemoryTransport.ok(empty), InMemoryTransport.ok(empty));
    TradeSmart client = sync();
    OptionChainSnapshot s =
        client.optionChainSnapshot(Exchange.NFO, "TCS30JUN26C2280", new BigDecimal("2280.00"), 3);
    assertThat(s.rows()).isEmpty();
    assertThat(jdata(0)).contains("\"strprc\":\"2280.00\"", "\"cnt\":\"3\"");
    client.optionChainSnapshot(Exchange.NFO, "TCS30JUN26C2280", "2.28e3");
    assertThat(jdata(1)).contains("\"strprc\":\"2280\"", "\"cnt\":\"25\"");
    assertThatThrownBy(() -> client.optionChainSnapshot("NFO", "TCS30JUN26C2280", "abc"))
        .isInstanceOf(RequestValidationException.class);
    assertThat(h.transport.count()).isEqualTo(2);
    assertThatThrownBy(() -> sync().optionChainSnapshot("XYZ", "TCS30JUN26C2280", "2280"))
        .isExactlyInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theAsyncSnapshotRefusesAnUnknownExchangeOrABadStrikeInItsFutureWithNothingSent() {
    AsyncTradeSmart client = async();
    assertThat(failure(client.optionChainSnapshot("XYZ", "TCS30JUN26C2280", "2280")))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("unknown exchange");
    assertThat(
            failure(client.optionChainSnapshot(Exchange.of("XYZ"), "TCS30JUN26C2280", "2280", 3)))
        .isExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(failure(client.optionChainSnapshot("NFO", "TCS30JUN26C2280", "abc")))
        .isInstanceOf(RequestValidationException.class);
    assertThat(failure(client.optionChainSnapshot(Exchange.NFO, "TCS30JUN26C2280", "2280", 0)))
        .isInstanceOf(RequestValidationException.class);
    assertThat(h.transport.calls()).isZero();
  }

  @Test
  void aWholeNumberOrDoubleStrikeIsSentAsItsTextOnTheBlockingClient() {
    String empty = "{\"stat\":\"Ok\",\"values\":[]}";
    for (int i = 0; i < 4; i++) {
      h.transport.reply(InMemoryTransport.ok(empty));
    }
    TradeSmart client = sync();
    String symbol = "NIFTY26NOV24000CE";
    client.optionChainSnapshot(Exchange.NFO, symbol, 24000);
    assertThat(jdata(0)).contains("\"strprc\":\"24000\"", "\"cnt\":\"25\"");
    client.optionChainSnapshot("NFO", symbol, 24000L, 3);
    assertThat(jdata(1)).contains("\"strprc\":\"24000\"", "\"cnt\":\"3\"");
    client.optionChainSnapshot("nfo", symbol, 24000.5);
    assertThat(jdata(2)).contains("\"strprc\":\"24000.5\"", "\"cnt\":\"25\"");
    client.optionChainSnapshot(Exchange.NFO, symbol, 0.1 + 0.2, 2);
    assertThat(jdata(3)).contains("\"strprc\":\"0.30000000000000004\"", "\"cnt\":\"2\"");
    for (double bad : new double[] {Double.NaN, Double.POSITIVE_INFINITY}) {
      assertThatThrownBy(() -> client.optionChainSnapshot("NFO", symbol, bad))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> assertThat(e.errors().get(0).loc()).containsExactly("strprc"));
      assertThatThrownBy(() -> client.optionChainSnapshot(Exchange.NFO, symbol, bad, 3))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> assertThat(e.errors().get(0).loc()).containsExactly("strprc"));
    }
    assertThat(h.transport.calls()).isEqualTo(4);
  }

  @Test
  void aWholeNumberOrDoubleStrikeIsSentAsItsTextOnTheAsyncClient() throws Exception {
    String empty = "{\"stat\":\"Ok\",\"values\":[]}";
    for (int i = 0; i < 4; i++) {
      h.transport.reply(InMemoryTransport.ok(empty));
    }
    AsyncTradeSmart client = async();
    String symbol = "NIFTY26NOV24000CE";
    join(client.optionChainSnapshot("NFO", symbol, 24000L));
    assertThat(jdata(0)).contains("\"strprc\":\"24000\"", "\"cnt\":\"25\"");
    join(client.optionChainSnapshot(Exchange.NFO, symbol, 24000, 3));
    assertThat(jdata(1)).contains("\"strprc\":\"24000\"", "\"cnt\":\"3\"");
    join(client.optionChainSnapshot(Exchange.NFO, symbol, 24000.5));
    assertThat(jdata(2)).contains("\"strprc\":\"24000.5\"", "\"cnt\":\"25\"");
    join(client.optionChainSnapshot("NFO", symbol, 1e-7, 2));
    assertThat(jdata(3)).contains("\"strprc\":\"0.0000001\"", "\"cnt\":\"2\"");
    for (double bad : new double[] {Double.NaN, Double.NEGATIVE_INFINITY}) {
      assertThat(failure(client.optionChainSnapshot(Exchange.NFO, symbol, bad)))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> assertThat(e.errors().get(0).loc()).containsExactly("strprc"));
      assertThat(failure(client.optionChainSnapshot("NFO", symbol, bad, 3)))
          .isInstanceOfSatisfying(
              RequestValidationException.class,
              e -> assertThat(e.errors().get(0).loc()).containsExactly("strprc"));
    }
    assertThat(h.transport.calls()).isEqualTo(4);
  }

  /** A chain whose contracts exercise every missing rule. */
  private static final String MIXED_CHAIN =
      "{\"stat\":\"Ok\",\"values\":["
          + "{\"exch\":\"NFO\",\"token\":\"1\",\"tsym\":\"A\",\"optt\":\"CE\",\"strprc\":\"100\"},"
          + "{\"exch\":\"NFO\",\"token\":\"2\",\"tsym\":\"\",\"optt\":\"PE\",\"strprc\":\"100\"},"
          + "{\"exch\":\"NFO\",\"token\":\"3\",\"optt\":\"CE\",\"strprc\":\"110\"},"
          + "{\"exch\":\"NFO\",\"optt\":\"PE\",\"strprc\":\"110.50\"},"
          + "{\"exch\":\"NFO\",\"token\":\"5\",\"optt\":\"XX\"},"
          + "{\"exch\":\"NFO\"},"
          + "{\"exch\":\"NFO\",\"token\":\"7\",\"tsym\":\"G\",\"optt\":\"pe\",\"strprc\":\"90\"},"
          + "{\"exch\":\"NFO\",\"token\":\"8\",\"tsym\":\"H\",\"optt\":\"CE\",\"strprc\":\"90\"}"
          + "]}";

  private static final List<String> MIXED_MISSING = List.of("A", "2", "3", "110.50 PE", "5", "? ?");

  /** The quote answer of each token of {@link #MIXED_CHAIN}. */
  private static InMemoryTransport.Reply mixedQuote(String token) {
    return switch (token) {
      case "1" -> InMemoryTransport.ok(NOT_OK_200); // APIException
      case "2" -> InMemoryTransport.status(404, NOT_OK_200); // NotFoundException
      case "3" -> InMemoryTransport.ok("not json"); // ResponseParseException
      case "5" -> InMemoryTransport.ok(quoteBody("5", "1.00")); // quoted, but no strike
      case "7" -> InMemoryTransport.ok(quoteBody("7", "2.00"));
      case "8" -> InMemoryTransport.ok(quoteBody("8", "3.00"));
      default -> throw new AssertionError(token);
    };
  }

  private static void assertMixedSnapshot(OptionChainSnapshot s) {
    assertThat(s.missing()).containsExactlyElementsOf(MIXED_MISSING);
    assertThat(s.rows()).extracting(ChainRow::tradingsymbol).containsExactly("H", "G");
    assertThat(s.rows()).extracting(ChainRow::optionType).containsExactly("CE", "PE");
    assertThat(s.rows().get(1).lastPrice()).isEqualByComparingTo("2.00");
  }

  @Test
  void contractSpecificQuoteFailuresAndUnusableContractsGoToMissing() throws Exception {
    h.transport.reply(InMemoryTransport.ok(MIXED_CHAIN));
    for (String token : List.of("1", "2", "3", "5", "7", "8")) {
      h.transport.reply(mixedQuote(token));
    }
    OptionChainSnapshot s = sync().optionChainSnapshot("NFO", "A", "100");
    List<String> quoted = new ArrayList<>();
    for (int i = 1; i < h.transport.count(); i++) {
      quoted.add(tokenOf(h.transport.body(i)));
    }
    assertThat(quoted).containsExactly("1", "2", "3", "5", "7", "8"); // no quote without a token
    assertMixedSnapshot(s);
  }

  @Test
  void anyOtherQuoteErrorPropagatesFromTheBlockingSnapshot() throws Exception {
    h.transport.reply(
        InMemoryTransport.ok(fixture("option_chain_success.json")),
        InMemoryTransport.ok(fixtureQuote("175200")),
        InMemoryTransport.status(401, SESSION_EXPIRED));
    assertThatThrownBy(() -> sync().optionChainSnapshot("NFO", "TCS30JUN26C2280", "2280"))
        .isExactlyInstanceOf(AuthenticationException.class);
    assertThat(h.transport.count()).isEqualTo(3); // the remaining contracts are not quoted
  }

  @Test
  void theAsyncSnapshotGivesTheSameRowsAndMissing() throws Exception {
    ByToken transport = new ByToken(fixture("option_chain_success.json"));
    for (String token : FIXTURE_TOKENS) {
      transport.answers.put(token, new Answer(200, fixtureQuote(token)));
    }
    assertFixtureSnapshot(
        join(async(transport).optionChainSnapshot("NFO", "TCS30JUN26C2280", "2280")));

    ByToken mixed = new ByToken(MIXED_CHAIN);
    mixed.answers.put("1", new Answer(200, NOT_OK_200));
    mixed.answers.put("2", new Answer(404, NOT_OK_200));
    mixed.answers.put("3", new Answer(200, "not json"));
    mixed.answers.put("5", new Answer(200, quoteBody("5", "1.00")));
    mixed.answers.put("7", new Answer(200, quoteBody("7", "2.00")));
    mixed.answers.put("8", new Answer(200, quoteBody("8", "3.00")));
    assertMixedSnapshot(
        join(async(mixed).optionChainSnapshot(Exchange.NFO, "A", new BigDecimal("100"), 4)));
    assertThat(mixed.quoted).containsExactlyInAnyOrder("1", "2", "3", "5", "7", "8");
  }

  @Test
  void theAsyncSnapshotKeepsAtMostTenQuotesInFlight() throws Exception {
    StringBuilder chain = new StringBuilder("{\"stat\":\"Ok\",\"values\":[");
    ByToken transport = new ByToken("");
    for (int i = 1; i <= 33; i++) {
      String token = "t" + i;
      chain
          .append(i == 1 ? "" : ",")
          .append("{\"exch\":\"NFO\",\"token\":\"")
          .append(token)
          .append("\",\"tsym\":\"S")
          .append(i)
          .append("\",\"optt\":\"")
          .append(i % 2 == 0 ? "PE" : "CE")
          .append("\",\"strprc\":\"")
          .append(1000 + i)
          .append("\"}");
      transport.answers.put(token, new Answer(200, quoteBody(token, "1.00")));
    }
    transport.chain = chain.append("]}").toString();
    transport.releaseWhenQuiet(300, 10, 33);

    OptionChainSnapshot s = join(async(transport).optionChainSnapshot("NFO", "S1", "1001"));

    assertThat(s.rows()).hasSize(33);
    assertThat(s.missing()).isEmpty();
    assertThat(transport.maxInFlight).isEqualTo(10);
    assertThat(transport.quoted).hasSize(33);
  }

  @Test
  void aFatalQuoteErrorCancelsTheRemainingAsyncQuotesFirst() throws Exception {
    StringBuilder chain = new StringBuilder("{\"stat\":\"Ok\",\"values\":[");
    ByToken transport = new ByToken("");
    for (int i = 1; i <= 30; i++) {
      String token = "t" + i;
      chain
          .append(i == 1 ? "" : ",")
          .append("{\"exch\":\"NFO\",\"token\":\"")
          .append(token)
          .append("\",\"optt\":\"CE\",\"strprc\":\"")
          .append(1000 + i)
          .append("\"}");
    }
    transport.chain = chain.append("]}").toString();
    transport.answers.put("t5", new Answer(401, SESSION_EXPIRED)); // the others never answer
    transport.waitForBeforeAnswering = 10; // t5 answers once ten quotes are in flight

    CompletableFuture<OptionChainSnapshot> future =
        async(transport).optionChainSnapshot("NFO", "S1", "1001");
    List<Boolean> cancelledWhenFailed = new CopyOnWriteArrayList<>();
    CompletableFuture<Void> seen =
        future.handle(
            (r, e) -> {
              for (CompletableFuture<RawResponse> held : transport.held) {
                cancelledWhenFailed.add(held.isCancelled());
              }
              return null;
            });

    assertThat(failure(future)).isExactlyInstanceOf(AuthenticationException.class);
    seen.get(20, TimeUnit.SECONDS);
    // Every quote call is cancelled before the result fails (SnapshotFanOut), and nine exchanges
    // were in flight. An exchange whose call was cancelled while its thread was still handing it
    // to the transport is cancelled by that thread right after (CallEngine: abandoned while handing
    // over), which can be a moment after the result failed (seen once on a GitHub runner), so the
    // exchanges are checked to end cancelled, not cancelled at that instant.
    assertThat(cancelledWhenFailed).hasSize(9);
    Poll.until(
        () -> transport.held.stream().allMatch(CompletableFuture::isCancelled),
        Duration.ofSeconds(5),
        () -> "every exchange in flight cancelled: " + cancelledWhenFailed);
    Thread.sleep(200); // nothing more is started once the error is seen
    assertThat(transport.quoted).hasSize(10);
  }

  @Test
  void cancellingOrTimingOutTheAsyncSnapshotCancelsTheQuotesInFlight() throws Exception {
    for (boolean cancel : List.of(true, false)) {
      StringBuilder chain = new StringBuilder("{\"stat\":\"Ok\",\"values\":[");
      for (int i = 1; i <= 15; i++) {
        chain
            .append(i == 1 ? "" : ",")
            .append("{\"exch\":\"NFO\",\"token\":\"t")
            .append(i)
            .append("\",\"optt\":\"CE\",\"strprc\":\"")
            .append(1000 + i)
            .append("\"}");
      }
      ByToken transport = new ByToken(chain.append("]}").toString()); // no quote ever answers
      CompletableFuture<OptionChainSnapshot> future =
          async(transport).optionChainSnapshot("NFO", "S1", "1001");
      awaitTrue(() -> transport.held.size() == 10);
      if (cancel) {
        future.cancel(true);
      } else {
        future.orTimeout(1, TimeUnit.MILLISECONDS);
      }
      awaitTrue(() -> transport.held.stream().allMatch(CompletableFuture::isCancelled));
      Thread.sleep(200); // and no other quote is started
      assertThat(transport.quoted).as("cancel=%s", cancel).hasSize(10);
    }
  }

  private static void awaitTrue(java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    Poll.until(condition, Duration.ofSeconds(20), () -> "condition not met in 20 s");
  }

  // ------------------------------------------------------------------ buildup

  private static final String TPSERIES =
      "[{\"stat\":\"Ok\",\"time\":\"20-11-2026 09:16:00\",\"ssboe\":\"1795153560\","
          + "\"intc\":\"1.0\",\"intoi\":\"10\"},"
          + "{\"stat\":\"Ok\",\"time\":\"20-11-2026 09:15:00\",\"ssboe\":\"1795153500\","
          + "\"intc\":\"1.0\",\"intoi\":\"-3\"},"
          + "{\"stat\":\"Ok\",\"time\":\"20-11-2026 09:14:00\",\"ssboe\":\"1795153440\","
          + "\"intc\":\"1.0\"}]";

  /** Midnight IST of {@link #NOW}'s day, in epoch seconds. */
  private static final long MIDNIGHT =
      OffsetDateTime.of(2026, 11, 20, 0, 0, 0, 0, IST).toEpochSecond();

  @Test
  void buildupIsOneQuoteThenOneOneMinuteSeriesFromMidnightIstToNow() throws Exception {
    h.transport.reply(
        InMemoryTransport.ok(fixture("get_quotes_success.json")), InMemoryTransport.ok(TPSERIES));
    BuildupReading r = sync().buildup("NSE", "11536");

    assertThat(endpoints()).containsExactly("GetQuotes", "TPSeries");
    assertThat(jdata(0)).contains("\"exch\":\"NSE\"", "\"token\":\"11536\"");
    assertThat(jdata(1))
        .contains(
            "\"exch\":\"NSE\"",
            "\"token\":\"11536\"",
            "\"st\":\"" + MIDNIGHT + "\"",
            "\"et\":\"" + NOW.getEpochSecond() + "\"",
            "\"intrv\":\"1\"");
    assertThat(r.priceChange()).isEqualByComparingTo("-26.00"); // 2099.00 - 2125.00
    assertThat(r.oiChange()).isEqualByComparingTo("7");
    assertThat(r.state()).isEqualTo(Buildup.SHORT_BUILDUP);
    assertThat(r.basis()).isEqualTo("since_open");
  }

  @Test
  void buildupOnTheSeriesFixtureAndOnNoDataIsNeutral() throws Exception {
    h.transport.reply(
        InMemoryTransport.ok(fixture("get_quotes_success.json")),
        InMemoryTransport.ok(fixture("tpseries_success.json")),
        InMemoryTransport.ok(fixture("get_quotes_success.json")),
        InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"no data\"}"));
    BuildupReading flat = sync().buildup(Exchange.NSE, "11536");
    assertThat(flat.oiChange()).isEqualByComparingTo("0");
    assertThat(flat.state()).isEqualTo(Buildup.NEUTRAL);
    BuildupReading none = sync().buildup(Exchange.NSE, "11536");
    assertThat(none.oiChange()).isNull();
    assertThat(none.priceChange()).isEqualByComparingTo("-26.00");
    assertThat(none.state()).isEqualTo(Buildup.NEUTRAL);
    assertThat(none.basis()).isEqualTo("since_open");
  }

  @Test
  void buildupOnTheAsyncClientIsTheSame() throws Exception {
    h.transport.reply(
        InMemoryTransport.ok(fixture("get_quotes_success.json")), InMemoryTransport.ok(TPSERIES));
    BuildupReading r = join(async().buildup("NSE", "11536"));
    assertThat(endpoints()).containsExactly("GetQuotes", "TPSeries");
    assertThat(jdata(1)).contains("\"st\":\"" + MIDNIGHT + "\"", "\"intrv\":\"1\"");
    assertThat(r)
        .isEqualTo(
            new BuildupReading(
                Buildup.SHORT_BUILDUP,
                new BigDecimal("-26.00"),
                new BigDecimal("7"),
                "since_open"));
    assertThatThrownBy(() -> sync().buildup("XYZ", "1"))
        .isInstanceOf(RequestValidationException.class);
  }

  // ------------------------------------------------------------------ a transport by token

  private record Answer(int status, String body) {}

  /**
   * Answers {@code GetOptionChain} with {@link #chain} and each {@code GetQuotes} by its token
   * (async only), counting the quotes in flight. A token without an answer never answers (until
   * cancelled). Optionally holds answers until a number of quotes is in flight, or until no new
   * quote has arrived for a while (then the most in flight is the SDK's own limit, whatever it is).
   */
  private static final class ByToken implements Transport {

    volatile String chain;
    final Map<String, Answer> answers = new ConcurrentHashMap<>();
    final List<String> quoted = new CopyOnWriteArrayList<>();
    final List<CompletableFuture<RawResponse>> held = new CopyOnWriteArrayList<>();
    volatile int maxInFlight;
    volatile int waitForBeforeAnswering;

    private final ExecutorService executor = Executors.newCachedThreadPool(DerivedTest::daemon);
    private final List<Pending> waiting = new ArrayList<>(); // guarded by this
    private int inFlight; // guarded by this
    private volatile long quietMillis; // 0: no quiet release
    private volatile int quietAtLeast; // the wave size the quiet release waits for
    private volatile int quietTotal; // the quotes the test expects in all
    private int answered; // guarded by this
    private long unmetSince; // guarded by this; 0: not waiting
    private @Nullable ScheduledFuture<?> quietRelease; // guarded by this
    private final ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(DerivedTest::daemon);
    private volatile boolean closed;

    private record Pending(CompletableFuture<RawResponse> future, Answer answer) {}

    ByToken(String chain) {
      this.chain = chain;
    }

    /**
     * Holds answers until no quote has arrived for {@code millis} and at least {@code min(atLeast,
     * total - answered)} wait, then lets them all go. Load-proof: a slow start of the SDK's wave
     * only delays the release. A wave that never fills is let go after 10 s (then the test's count
     * assertion fails instead of the test hanging).
     */
    void releaseWhenQuiet(long millis, int atLeast, int total) {
      this.quietAtLeast = atLeast;
      this.quietTotal = total;
      this.quietMillis = millis;
    }

    @Override
    public RawResponse send(PreparedRequest request, SendOptions options) {
      throw new AssertionError("the async snapshot never blocks on a request");
    }

    @Override
    public CompletableFuture<RawResponse> sendAsync(PreparedRequest request, SendOptions options) {
      CompletableFuture<RawResponse> result = new CompletableFuture<>();
      byte[] bytes = request.body();
      String body = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
      String endpoint = endpoint(request);
      executor.execute(
          () -> {
            options.onSent().run();
            if (endpoint.equals("GetOptionChain")) {
              result.complete(new RawResponse(200, Map.of(), chain));
              return;
            }
            String token = tokenOf(body);
            quoted.add(token);
            arrive(token, result);
          });
      return result;
    }

    private void arrive(String token, CompletableFuture<RawResponse> result) {
      Answer answer = answers.get(token);
      List<Pending> release = new ArrayList<>();
      synchronized (this) {
        inFlight++;
        maxInFlight = Math.max(maxInFlight, inFlight);
        if (answer == null) {
          held.add(result);
        } else {
          waiting.add(new Pending(result, answer));
        }
        if (quietMillis > 0) {
          if (quietRelease != null) {
            quietRelease.cancel(false);
          }
          quietRelease = timer.schedule(this::releaseWaiting, quietMillis, TimeUnit.MILLISECONDS);
        } else if (inFlight >= waitForBeforeAnswering) {
          release.addAll(takeWaiting());
        }
      }
      answer(release);
    }

    private void releaseWaiting() {
      List<Pending> release;
      synchronized (this) {
        int wanted = Math.min(quietAtLeast, quietTotal - answered);
        long now = System.nanoTime();
        if (waiting.size() < wanted) {
          if (unmetSince == 0) {
            unmetSince = now;
          }
          if (now - unmetSince < TimeUnit.SECONDS.toNanos(10)) {
            quietRelease = timer.schedule(this::releaseWaiting, quietMillis, TimeUnit.MILLISECONDS);
            return; // quiet, but the wave is not complete yet: keep waiting
          }
        }
        unmetSince = 0;
        release = takeWaiting();
        answered += release.size();
      }
      answer(release);
    }

    /** The waiting answers, no longer in flight; hold the lock. */
    private List<Pending> takeWaiting() {
      List<Pending> release = new ArrayList<>(waiting);
      waiting.clear();
      inFlight -= release.size();
      return release;
    }

    private void answer(List<Pending> release) {
      for (Pending p : release) {
        executor.execute(
            () ->
                p.future()
                    .complete(new RawResponse(p.answer().status(), Map.of(), p.answer().body())));
      }
    }

    @Override
    public boolean isClosed() {
      return closed;
    }

    @Override
    public void close() {
      closed = true;
      executor.shutdownNow();
      timer.shutdownNow();
    }
  }

  private static Thread daemon(Runnable task) {
    Thread t = new Thread(task, "by-token-transport");
    t.setDaemon(true);
    return t;
  }
}
