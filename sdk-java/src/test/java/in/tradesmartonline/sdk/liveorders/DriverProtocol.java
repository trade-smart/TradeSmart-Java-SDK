package in.tradesmartonline.sdk.liveorders;

import static java.nio.charset.StandardCharsets.UTF_8;

import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.NetworkException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.RequestTimeoutException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import in.tradesmartonline.sdk.params.DownloadInstrumentsParams;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.HistoricalDataParams;
import in.tradesmartonline.sdk.params.HoldingsParams;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.ModifyOrderParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.OrderMarginParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The value encoding and the error replies of the live-order driver protocol
 * (specifications/live-driver.md): the handshake line; the JSON the driver writes (ASCII only, so
 * no character encoding can change a reply); the strict conversion of a request's arguments to the
 * SDK's own types, before any call; the results and error objects it writes; and the masking of
 * every text it writes to stderr or in an error.
 *
 * <p>Test code: the driver runs from the test sources, never from the SDK jar. It writes no token,
 * secret key, checksum or auth code anywhere, and no account id except the handshake's {@code
 * client_id}: account-id keys are removed from every value it writes at any depth, and every text
 * is masked by {@link Masker}.
 */
public final class DriverProtocol {

  /** The SDK's name in the handshake. */
  public static final String SDK = "java";

  /** The protocol version (2 added the OCO calls). */
  public static final int PROTOCOL = 2;

  /** The contract name of an ambiguous outcome. */
  static final String UNKNOWN = "OrderStatusUnknownError";

  static final String MASK = "***";

  /** The deepest nesting written or read (the SDK's JSON reader stops at the same depth). */
  static final int MAX_DEPTH = JsonReader.MAX_DEPTH;

  /** Keys that hold an account id; removed at any depth (contract names and wire keys alike). */
  static final Set<String> ACCOUNT_KEYS =
      Set.of("client_id", "user_id", "account_id", "uid", "actid");

  /** Keys whose values are secrets; masked at any depth. */
  static final Set<String> SECRET_KEYS =
      Set.of(
          "susertoken",
          "access_token",
          "accesstoken",
          "refresh_token",
          "secret_key",
          "app_key",
          "api_secret",
          "checksum",
          "jkey",
          "password",
          "authorization");

  /** Errors that say "nothing was sent"; after a write was handed over they cannot be believed. */
  private static final Set<String> PRE_SEND =
      Set.of("ValueError", "RequestValidationError", "ConfigurationError");

  private static final Pattern INTEGER = Pattern.compile("-?(?:0|[1-9][0-9]*)");
  private static final Pattern NUMBER =
      Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
  private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

  private DriverProtocol() {}

  // ------------------------------------------------------------------ the handshake

  /**
   * The handshake (live-driver.md, "Handshake").
   *
   * @param sdk the SDK's name ({@code java})
   * @param version the SDK's version
   * @param environment the environment the client was built for ({@code uat}, {@code production})
   * @param clientId the account the client holds (the one account id the driver writes)
   * @param run the run's nonce, echoed unchanged
   * @param protocol the protocol version
   */
  public record Hello(
      String sdk, String version, String environment, String clientId, String run, int protocol) {

    /** Checks that no component is null. */
    public Hello {
      Objects.requireNonNull(sdk, "sdk");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(environment, "environment");
      Objects.requireNonNull(clientId, "clientId");
      Objects.requireNonNull(run, "run");
    }

    /**
     * The Java SDK's handshake: {@code sdk} {@code java}, this SDK's version, protocol 2.
     *
     * @param environment the environment name
     * @param clientId the client's account id
     * @param run the nonce
     * @return the handshake
     */
    public static Hello of(String environment, String clientId, String run) {
      return new Hello(SDK, Version.VERSION, environment, clientId, run, PROTOCOL);
    }

    /** {@return the handshake line, without its newline} */
    public String line() {
      Map<String, @Nullable Object> hello = new LinkedHashMap<>();
      hello.put("sdk", sdk);
      hello.put("version", version);
      hello.put("environment", environment);
      hello.put("client_id", clientId);
      hello.put("run", run);
      hello.put("protocol", (long) protocol);
      Map<String, @Nullable Object> line = new LinkedHashMap<>();
      line.put("hello", hello);
      return json(line);
    }
  }

  // ------------------------------------------------------------------ masking

  /**
   * Masks the secrets in a text: bearer tokens and secret {@code key: value} / {@code key=value}
   * pairs (the SDK's own redaction), and every known secret value (the token, the keys, the nonce,
   * the account id), ignoring case. Values shorter than four characters are not known secrets: they
   * could match ordinary text. Thread-safe.
   */
  public static final class Masker {

    private static final Pattern SECRET_NAME =
        Pattern.compile(
            "TOKEN|SECRET|KEY|PASSWORD|CHECKSUM|AUTH|CODE|ACCOUNT|CLIENT_ID",
            Pattern.CASE_INSENSITIVE);
    private static final int MIN_SECRET = 4;

    private final Set<String> values = new LinkedHashSet<>();
    private volatile List<Pattern> patterns = List.of();

    /**
     * A masker knowing {@code secrets}.
     *
     * @param secrets the secret values
     */
    public Masker(Collection<String> secrets) {
      for (String secret : secrets) {
        add(secret);
      }
    }

    /**
     * Adds a secret value (ignored when shorter than four characters after stripping).
     *
     * @param secret the value
     */
    public synchronized void add(@Nullable String secret) {
      if (secret == null) {
        return;
      }
      String value = secret.strip();
      if (value.length() < MIN_SECRET || !values.add(value)) {
        return;
      }
      patterns =
          values.stream()
              .sorted(Comparator.comparingInt(String::length).reversed())
              .map(
                  v ->
                      Pattern.compile(
                          Pattern.quote(v), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE))
              .toList();
    }

    /**
     * {@code text} with every secret masked.
     *
     * @param text the text, or {@code null}
     * @return the masked text ({@code ""} for {@code null})
     */
    public String mask(@Nullable String text) {
      if (text == null || text.isEmpty()) {
        return "";
      }
      String out = Redactor.redact(text);
      for (Pattern pattern : patterns) {
        out = pattern.matcher(out).replaceAll(MASK);
      }
      return out;
    }

    /**
     * The secret values of an environment: every variable whose name says token, secret, key,
     * password, checksum, auth, code, account or client id.
     *
     * @param env the environment
     * @return the values
     */
    public static List<String> envSecrets(Map<String, String> env) {
      List<String> found = new ArrayList<>();
      for (Map.Entry<String, String> e : env.entrySet()) {
        if (e.getValue() != null && SECRET_NAME.matcher(e.getKey()).find()) {
          found.add(e.getValue());
        }
      }
      return found;
    }
  }

  /** One masked line per entry, to stderr in the program. */
  public static final class Log {

    private final PrintStream sink;
    private final Masker masker;

    /**
     * A log writing to {@code sink}.
     *
     * @param sink where the lines go
     * @param masker what masks them
     */
    public Log(PrintStream sink, Masker masker) {
      this.sink = Objects.requireNonNull(sink, "sink");
      this.masker = Objects.requireNonNull(masker, "masker");
    }

    /** {@return the masker} */
    public Masker masker() {
      return masker;
    }

    /**
     * Writes {@code text} masked, as one line.
     *
     * @param text the text
     */
    public void line(String text) {
      sink.println(masker.mask(text).replace('\r', ' ').replace('\n', ' '));
      sink.flush();
    }
  }

  /**
   * An output stream that masks each line before it reaches {@code target}: the driver's standard
   * error, and its standard output once the protocol stream has been taken. A line is written whole
   * (a partial line is held until its newline, so a secret split across two writes is still
   * masked), or in pieces of 64 KiB when it is longer. {@link #drain()} writes what is held.
   */
  public static final class RedactingOutput extends OutputStream {

    private static final int MAX_HELD = 65_536;

    private final OutputStream target;
    private final Masker masker;
    private final ByteArrayOutputStream held = new ByteArrayOutputStream();

    /**
     * A stream masking into {@code target}.
     *
     * @param target the real stream
     * @param masker what masks each line
     */
    public RedactingOutput(OutputStream target, Masker masker) {
      this.target = Objects.requireNonNull(target, "target");
      this.masker = Objects.requireNonNull(masker, "masker");
    }

    @Override
    public synchronized void write(int b) throws IOException {
      held.write(b);
      if (b == '\n' || held.size() >= MAX_HELD) {
        emit();
      }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      for (int i = off; i < off + len; i++) {
        held.write(b[i]);
        if (b[i] == '\n' || held.size() >= MAX_HELD) {
          emit();
        }
      }
    }

    @Override
    public synchronized void flush() throws IOException {
      target.flush();
    }

    /**
     * Writes the held partial line, masked, and flushes.
     *
     * @throws IOException when the target fails
     */
    public synchronized void drain() throws IOException {
      if (held.size() > 0) {
        emit();
      }
      target.flush();
    }

    @Override
    public void close() throws IOException {
      drain();
    }

    private void emit() throws IOException {
      String text = held.toString(UTF_8);
      held.reset();
      target.write(masker.mask(text).getBytes(UTF_8));
      target.flush();
    }
  }

  // ------------------------------------------------------------------ JSON

  /**
   * Writes {@code value} as compact JSON, ASCII only: every character outside printable ASCII is a
   * {@code \}{@code uXXXX} escape (a lone surrogate too), so a reply means the same in any
   * encoding. Accepts maps with string keys, lists, strings, booleans, {@code null}, {@link
   * JsonNumber}, {@code BigDecimal} and {@code BigInteger} (as numbers), and the integer types; a
   * {@code double} is written only when finite (else {@code null}).
   *
   * @param value the value
   * @return the JSON text
   * @throws IllegalArgumentException for any other value or a nesting deeper than the reader's
   */
  public static String json(@Nullable Object value) {
    StringBuilder out = new StringBuilder();
    write(out, value, 0);
    return out.toString();
  }

  private static void write(StringBuilder out, @Nullable Object value, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalArgumentException("a value nested too deeply to write");
    }
    if (value == null) {
      out.append("null");
    } else if (value instanceof String s) {
      string(out, s);
    } else if (value instanceof Boolean b) {
      out.append(b.booleanValue() ? "true" : "false");
    } else if (value instanceof JsonNumber n) {
      if (!NUMBER.matcher(n.text()).matches()) {
        throw new IllegalArgumentException("a JSON number whose text is not a number");
      }
      out.append(n.text());
    } else if (value instanceof BigDecimal d) {
      out.append(d.toString()); // the scientific form when long: always a valid JSON number
    } else if (value instanceof Long
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte
        || value instanceof BigInteger) {
      out.append(value);
    } else if (value instanceof Double || value instanceof Float) {
      double d = ((Number) value).doubleValue();
      out.append(Double.isFinite(d) ? Double.toString(d) : "null");
    } else if (value instanceof Map<?, ?> map) {
      out.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> e : map.entrySet()) {
        if (!(e.getKey() instanceof String key)) {
          throw new IllegalArgumentException("a map key that is not a string");
        }
        if (!first) {
          out.append(',');
        }
        first = false;
        string(out, key);
        out.append(':');
        write(out, e.getValue(), depth + 1);
      }
      out.append('}');
    } else if (value instanceof Collection<?> list) {
      out.append('[');
      boolean first = true;
      for (Object item : list) {
        if (!first) {
          out.append(',');
        }
        first = false;
        write(out, item, depth + 1);
      }
      out.append(']');
    } else {
      throw new IllegalArgumentException("no JSON form for a " + value.getClass().getSimpleName());
    }
  }

  private static void string(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20 || c > 0x7e) {
            out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  /**
   * Parses one JSON text with the SDK's strict reader (numbers kept as their exact text).
   *
   * @param text the text
   * @return the value
   * @throws RuntimeException when it is not JSON
   */
  static @Nullable Object parse(String text) {
    return JsonReader.parse(text);
  }

  // ------------------------------------------------------------------ arguments

  /** An argument the driver cannot convert: refused as {@code ValueError}, nothing is called. */
  static final class ArgumentError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    ArgumentError(String message) {
      super(message);
    }
  }

  /**
   * The arguments of one request, converted strictly before the SDK call: a value of the wrong JSON
   * type, a decimal that is not one (or is a JSON fraction: a binary float is never used), and an
   * argument the method does not take are refused ({@link ArgumentError}). {@code null} means
   * absent. Each conversion marks its argument used; {@link #done()} refuses any other.
   */
  static final class Args {

    private final Map<String, @Nullable Object> values;
    private final Set<String> used = new HashSet<>();

    Args(Map<String, @Nullable Object> values) {
      this.values = values;
    }

    @Nullable Object take(String name) {
      used.add(name);
      return values.get(name);
    }

    /** Refuses every argument that was not taken (an absent {@code null} one is no argument). */
    void done() {
      Set<String> unknown = new TreeSet<>();
      for (Map.Entry<String, @Nullable Object> e : values.entrySet()) {
        if (e.getValue() != null && !used.contains(e.getKey())) {
          unknown.add(e.getKey());
        }
      }
      if (!unknown.isEmpty()) {
        throw new ArgumentError(
            "arguments this method does not take: " + String.join(", ", unknown));
      }
    }

    /** {@code value} after {@link #done()}: the last argument of a call, evaluated before it. */
    <T> T last(T value) {
      done();
      return value;
    }

    String required(String name) {
      Object value = take(name);
      if (!(value instanceof String s) || s.isEmpty()) {
        throw new ArgumentError(name + " must be a non-empty string");
      }
      return s;
    }

    void text(String name, Consumer<String> setter) {
      Object value = take(name);
      if (value == null) {
        return;
      }
      if (!(value instanceof String s)) {
        throw new ArgumentError(name + " must be a string");
      }
      setter.accept(s);
    }

    void whole(String name, LongConsumer setter) {
      Object value = take(name);
      if (value != null) {
        setter.accept(longValue(name, value));
      }
    }

    void count(String name, IntConsumer setter) {
      Object value = take(name);
      if (value != null) {
        setter.accept(intValue(name, value));
      }
    }

    int requiredCount(String name) {
      Object value = take(name);
      if (value == null) {
        throw new ArgumentError(name + " is required");
      }
      return intValue(name, value);
    }

    void flag(String name, Consumer<Boolean> setter) {
      Object value = take(name);
      if (value == null) {
        return;
      }
      if (!(value instanceof Boolean b)) {
        throw new ArgumentError(name + " must be true or false");
      }
      setter.accept(b);
    }

    boolean requiredFlag(String name) {
      Object value = take(name);
      if (!(value instanceof Boolean b)) {
        throw new ArgumentError(name + " must be true or false");
      }
      return b;
    }

    void decimal(String name, Consumer<BigDecimal> setter) {
      Object value = take(name);
      if (value != null) {
        setter.accept(decimalValue(name, value));
      }
    }

    BigDecimal requiredDecimal(String name) {
      Object value = take(name);
      if (value == null) {
        throw new ArgumentError(name + " is required");
      }
      return decimalValue(name, value);
    }

    void time(String name, Consumer<TimeInput> setter) {
      Object value = take(name);
      if (value != null) {
        setter.accept(timeValue(name, value));
      }
    }

    TimeInput requiredTime(String name) {
      Object value = take(name);
      if (value == null) {
        throw new ArgumentError(name + " is required");
      }
      return timeValue(name, value);
    }

    void leg(String name, Consumer<OcoLeg> setter) {
      Object value = take(name);
      if (value == null) {
        return;
      }
      if (!(value instanceof Map<?, ?> map)) {
        throw new ArgumentError(name + " must be an object (an OCO leg)");
      }
      @SuppressWarnings("unchecked")
      Args leg = new Args((Map<String, @Nullable Object>) map);
      OcoLeg.Builder b = OcoLeg.builder();
      leg.decimal("trigger_value", b::triggerValue);
      leg.decimal("price", b::price);
      leg.text("order_type", b::orderType);
      leg.decimal("trigger_price", b::triggerPrice);
      try {
        leg.done();
      } catch (ArgumentError e) {
        throw new ArgumentError(name + ": " + e.getMessage());
      }
      setter.accept(b.build());
    }

    private static long longValue(String name, Object value) {
      if (value instanceof JsonNumber n && INTEGER.matcher(n.text()).matches()) {
        try {
          return Long.parseLong(n.text());
        } catch (NumberFormatException e) {
          // out of range: refused below
        }
      }
      throw new ArgumentError(name + " must be a whole number");
    }

    private static int intValue(String name, Object value) {
      long v = longValue(name, value);
      if (v != (int) v) {
        throw new ArgumentError(name + " must be a whole number");
      }
      return (int) v;
    }

    private static BigDecimal decimalValue(String name, Object value) {
      if (value instanceof String s) {
        try {
          return new BigDecimal(s.strip());
        } catch (NumberFormatException e) {
          throw new ArgumentError(name + " is not a decimal number");
        }
      }
      if (value instanceof JsonNumber n && INTEGER.matcher(n.text()).matches()) {
        return new BigDecimal(n.text()); // a whole number is exact; a fraction must be a string
      }
      throw new ArgumentError(name + " must be a decimal string");
    }

    private static TimeInput timeValue(String name, Object value) {
      if (value instanceof String s) {
        try {
          if (DATE.matcher(s).matches()) {
            return TimeInput.of(LocalDate.parse(s));
          }
          return TimeInput.of(OffsetDateTime.parse(s));
        } catch (DateTimeParseException e) {
          throw new ArgumentError(name + " is not a date or an ISO 8601 instant");
        }
      }
      return TimeInput.ofEpochSecond(longValue(name, value));
    }
  }

  // ------------------------------------------------------------------ the SDK's parameters

  /** The parameter objects of the calls, from their contract (snake_case) argument names. */
  static final class Params {

    private Params() {}

    static PlaceOrderParams placeOrder(Args a) {
      PlaceOrderParams.Builder b = PlaceOrderParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.whole("quantity", b::quantity);
      a.text("transaction_type", b::transactionType);
      a.text("product", b::product);
      a.text("order_type", b::orderType);
      a.decimal("price", b::price);
      a.decimal("trigger_price", b::triggerPrice);
      a.text("validity", b::validity);
      a.whole("disclosed_quantity", b::disclosedQuantity);
      a.flag("amo", b::amo);
      a.text("tag", b::tag);
      a.decimal("book_loss_price", b::bookLossPrice);
      a.decimal("book_profit_price", b::bookProfitPrice);
      a.decimal("trail_price", b::trailPrice);
      a.decimal("market_protection", b::marketProtection);
      a.text("algo_id", b::algoId);
      a.done();
      return b.build();
    }

    static PlaceSlicedOrderParams placeSlicedOrder(Args a) {
      PlaceSlicedOrderParams.Builder b = PlaceSlicedOrderParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.whole("quantity", b::quantity);
      a.text("transaction_type", b::transactionType);
      a.text("product", b::product);
      a.text("order_type", b::orderType);
      a.decimal("price", b::price);
      a.decimal("trigger_price", b::triggerPrice);
      a.text("validity", b::validity);
      a.whole("disclosed_quantity", b::disclosedQuantity);
      a.flag("amo", b::amo);
      a.text("tag", b::tag);
      a.decimal("book_loss_price", b::bookLossPrice);
      a.decimal("book_profit_price", b::bookProfitPrice);
      a.decimal("trail_price", b::trailPrice);
      a.decimal("market_protection", b::marketProtection);
      a.text("algo_id", b::algoId);
      a.whole("max_slice_quantity", b::maxSliceQuantity);
      a.count("max_slices", b::maxSlices);
      a.done();
      return b.build();
    }

    static ModifyOrderParams modifyOrder(Args a) {
      ModifyOrderParams.Builder b = ModifyOrderParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.whole("quantity", b::quantity);
      a.decimal("price", b::price);
      a.text("order_type", b::orderType);
      a.text("product", b::product);
      a.decimal("trigger_price", b::triggerPrice);
      a.text("validity", b::validity);
      a.text("tag", b::tag);
      a.decimal("book_loss_price", b::bookLossPrice);
      a.decimal("book_profit_price", b::bookProfitPrice);
      a.decimal("trail_price", b::trailPrice);
      a.text("algo_id", b::algoId);
      a.done();
      return b.build();
    }

    static PlaceGttParams placeGtt(Args a) {
      PlaceGttParams.Builder b = PlaceGttParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.text("alert_type", b::alertType);
      a.decimal("trigger_value", b::triggerValue);
      a.whole("quantity", b::quantity);
      a.text("transaction_type", b::transactionType);
      a.text("product", b::product);
      a.text("order_type", b::orderType);
      a.text("tag", b::tag);
      a.decimal("price", b::price);
      a.decimal("trigger_price", b::triggerPrice);
      a.text("validity", b::validity);
      a.text("alert_validity", b::alertValidity);
      a.whole("disclosed_quantity", b::disclosedQuantity);
      a.done();
      return b.build();
    }

    static ModifyGttParams modifyGtt(Args a) {
      ModifyGttParams.Builder b = ModifyGttParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.text("alert_type", b::alertType);
      a.decimal("trigger_value", b::triggerValue);
      a.whole("quantity", b::quantity);
      a.text("transaction_type", b::transactionType);
      a.text("product", b::product);
      a.text("order_type", b::orderType);
      a.text("tag", b::tag);
      a.decimal("price", b::price);
      a.decimal("trigger_price", b::triggerPrice);
      a.text("validity", b::validity);
      a.text("alert_validity", b::alertValidity);
      a.whole("disclosed_quantity", b::disclosedQuantity);
      a.done();
      return b.build();
    }

    static PlaceOcoParams placeOco(Args a) {
      PlaceOcoParams.Builder b = PlaceOcoParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.text("transaction_type", b::transactionType);
      a.whole("quantity", b::quantity);
      a.text("product", b::product);
      a.leg("stop_loss", b::stopLoss);
      a.leg("target", b::target);
      a.text("tag", b::tag);
      a.text("validity", b::validity);
      a.text("alert_validity", b::alertValidity);
      a.done();
      return b.build();
    }

    static ModifyOcoParams modifyOco(Args a) {
      ModifyOcoParams.Builder b = ModifyOcoParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.text("transaction_type", b::transactionType);
      a.whole("quantity", b::quantity);
      a.text("product", b::product);
      a.leg("stop_loss", b::stopLoss);
      a.leg("target", b::target);
      a.text("tag", b::tag);
      a.text("validity", b::validity);
      a.text("alert_validity", b::alertValidity);
      a.done();
      return b.build();
    }

    static OrderMarginParams orderMargin(Args a) {
      OrderMarginParams.Builder b = OrderMarginParams.builder();
      a.text("exchange", b::exchange);
      a.text("tradingsymbol", b::tradingsymbol);
      a.whole("quantity", b::quantity);
      a.decimal("price", b::price);
      a.text("product", b::product);
      a.text("transaction_type", b::transactionType);
      a.text("order_type", b::orderType);
      a.decimal("trigger_price", b::triggerPrice);
      a.decimal("book_loss_price", b::bookLossPrice);
      a.text("order_id", b::orderId);
      a.text("sno_number", b::snoNumber);
      a.done();
      return b.build();
    }

    static HoldingsParams holdings(Args a) {
      HoldingsParams.Builder b = HoldingsParams.builder();
      a.text("product", b::product);
      a.done();
      return b.build();
    }

    static HistoricalDataParams historicalData(Args a) {
      HistoricalDataParams.Builder b = HistoricalDataParams.builder();
      a.time("from_date", b::from);
      a.time("to_date", b::to);
      Object interval = a.take("interval");
      if (interval instanceof String s) {
        b.interval(s);
      } else if (interval != null) {
        b.interval(Args.intValue("interval", interval));
      }
      a.done();
      return b.build();
    }

    static DownloadInstrumentsParams downloadInstruments(Args a) {
      DownloadInstrumentsParams.Builder b = DownloadInstrumentsParams.builder();
      a.text("dest_dir", b::destDir);
      a.flag("force", b::force);
      a.done();
      return b.build();
    }

    /**
     * The {@code request} payload: JSON numbers as exact SDK values, nested maps and lists kept.
     */
    static Map<String, ?> payload(Args a) {
      Object payload = a.take("payload");
      if (!(payload instanceof Map<?, ?> map)) {
        throw new ArgumentError("payload must be an object");
      }
      @SuppressWarnings("unchecked")
      Map<String, ?> converted = (Map<String, ?>) payloadValue(map, 0);
      return converted;
    }

    private static @Nullable Object payloadValue(@Nullable Object value, int depth) {
      if (depth > MAX_DEPTH) {
        throw new ArgumentError("payload is nested too deeply");
      }
      if (value instanceof JsonNumber n) {
        return INTEGER.matcher(n.text()).matches() && n.text().length() < 19
            ? (Object) Long.valueOf(n.text())
            : new BigDecimal(n.text());
      }
      if (value instanceof Map<?, ?> map) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
          out.put(String.valueOf(e.getKey()), payloadValue(e.getValue(), depth + 1));
        }
        return out;
      }
      if (value instanceof List<?> list) {
        List<@Nullable Object> out = new ArrayList<>();
        for (Object item : list) {
          out.add(payloadValue(item, depth + 1));
        }
        return out;
      }
      return value;
    }

    static RequestParams request(Args a) {
      RequestParams.Builder b =
          RequestParams.builder().stateChanging(a.requiredFlag("state_changing"));
      Object expect = a.take("expect");
      if (expect != null) {
        if (!(expect instanceof String s) || !(s.equals("object") || s.equals("list"))) {
          throw new ArgumentError("expect must be \"object\" or \"list\"");
        }
        b.expect(s.equals("list") ? Expect.LIST : Expect.OBJECT);
      }
      a.done();
      return b.build();
    }
  }

  // ------------------------------------------------------------------ results

  /**
   * A value in the protocol's encoding (conformance README, "Value encoding"): a record becomes an
   * object of its contract (snake_case) names, its decimals strings and its {@code raw} and {@code
   * extra} kept as the wire has them (keys unchanged, numbers as numbers); instants are ISO 8601
   * with the IST offset, dates {@code YYYY-MM-DD}, times {@code HH:MM}; account-id keys are removed
   * and secret-named values masked at any depth.
   *
   * @param value the SDK's return value
   * @return the encoded value
   * @throws IllegalStateException for a value with no encoding
   */
  static @Nullable Object result(@Nullable Object value) {
    return scrub(encode(value, false, 0), 0);
  }

  private static @Nullable Object encode(@Nullable Object value, boolean wire, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalStateException("a result nested too deeply to encode");
    }
    if (value == null || value instanceof String || value instanceof Boolean) {
      return value;
    }
    if (value instanceof Long
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte) {
      return ((Number) value).longValue();
    }
    if (value instanceof BigDecimal d) {
      return wire ? new JsonNumber(d.toString()) : d.toString();
    }
    if (value instanceof BigInteger i) {
      return wire ? new JsonNumber(i.toString()) : i.toString();
    }
    if (value instanceof JsonNumber n) {
      return wire ? n : n.text();
    }
    if (value instanceof Double || value instanceof Float) {
      double d = ((Number) value).doubleValue();
      return Double.isFinite(d) ? d : null;
    }
    if (value instanceof OffsetDateTime t) {
      return t.withOffsetSameInstant(IST).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
    if (value instanceof ZonedDateTime t) {
      return encode(t.toOffsetDateTime(), wire, depth);
    }
    if (value instanceof Instant t) {
      return encode(t.atOffset(IST), wire, depth);
    }
    if (value instanceof LocalDate d) {
      return d.toString();
    }
    if (value instanceof LocalTime t) {
      return t.format(HH_MM);
    }
    if (value instanceof Duration d) {
      return new JsonNumber(
          BigDecimal.valueOf(d.toNanos(), 9).stripTrailingZeros().toPlainString());
    }
    if (value instanceof Path p) {
      return p.toString();
    }
    if (value instanceof Optional<?> o) {
      return encode(o.orElse(null), wire, depth);
    }
    if (value instanceof Enum<?> e) {
      return e.name();
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>();
      for (Map.Entry<?, ?> e : map.entrySet()) {
        out.put(String.valueOf(e.getKey()), encode(e.getValue(), true, depth + 1));
      }
      return out;
    }
    if (value instanceof Collection<?> items) {
      List<@Nullable Object> out = new ArrayList<>();
      for (Object item : items) {
        out.add(encode(item, wire, depth + 1));
      }
      return out;
    }
    if (value instanceof Record record) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>();
      for (RecordComponent component : record.getClass().getRecordComponents()) {
        Object item;
        try {
          item = component.getAccessor().invoke(record);
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException("a result field cannot be read", e);
        }
        String name = snake(component.getName());
        out.put(name, encode(item, wire || name.equals("raw") || name.equals("extra"), depth + 1));
      }
      return out;
    }
    if (value.getClass().getPackageName().equals("in.tradesmartonline.sdk.enums")) {
      return value.toString(); // an open wire enum prints as its wire value
    }
    throw new IllegalStateException(
        "no protocol encoding for a " + value.getClass().getSimpleName());
  }

  /** {@code orderId} to {@code order_id}, {@code mNum} to {@code m_num}. */
  static String snake(String name) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (Character.isUpperCase(c)) {
        out.append('_').append(Character.toLowerCase(c));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * {@code value} with the account-id keys removed and the secret-named values masked, at any
   * depth.
   */
  static @Nullable Object scrub(@Nullable Object value, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalStateException("a value nested too deeply to scrub");
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, @Nullable Object> out = new LinkedHashMap<>();
      for (Map.Entry<?, ?> e : map.entrySet()) {
        String key = String.valueOf(e.getKey());
        String lower = key.toLowerCase(Locale.ROOT);
        if (ACCOUNT_KEYS.contains(lower)) {
          continue;
        }
        out.put(key, SECRET_KEYS.contains(lower) ? MASK : scrub(e.getValue(), depth + 1));
      }
      return out;
    }
    if (value instanceof List<?> list) {
      List<@Nullable Object> out = new ArrayList<>();
      for (Object item : list) {
        out.add(scrub(item, depth + 1));
      }
      return out;
    }
    return value;
  }

  /**
   * A response body as the protocol's {@code raw}: the bytes as UTF-8 (an invalid byte replaced, as
   * the SDK reads them), parsed by the SDK's strict reader (numbers kept exactly), account ids
   * removed and secret-named values masked.
   *
   * @throws Unreplyable when the body is not JSON
   */
  static @Nullable Object wireBody(byte[] body) {
    Object parsed;
    try {
      parsed = parse(new String(body, UTF_8));
    } catch (RuntimeException e) {
      throw new Unreplyable("the response body is not JSON");
    }
    return scrub(parsed, 0);
  }

  /** The SDK answered but its outcome cannot be put in a reply: never a success, never a guess. */
  static final class Unreplyable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Unreplyable(String message) {
      super(message);
    }
  }

  // ------------------------------------------------------------------ errors

  /**
   * What an error reply needs to know about its call.
   *
   * @param method the protocol method
   * @param write whether the call is state-changing
   * @param sentAny whether any request was handed over during the call
   * @param writeSent whether a state-changing request was handed over during the call
   * @param masker masks every text
   * @param partial builds the partial result of a sliced order (wire bodies included)
   */
  record ErrorContext(
      String method,
      boolean write,
      boolean sentAny,
      boolean writeSent,
      Masker masker,
      java.util.function.Function<SlicedOrderResult, Map<String, @Nullable Object>> partial) {}

  /** The contract name an SDK error maps to, or {@code null} when it is none of them. */
  static @Nullable String contractName(Throwable t) {
    if (t instanceof OrderRejectedException) {
      return "OrderRejectedError";
    }
    if (t instanceof AuthenticationException) {
      return "AuthenticationError";
    }
    if (t instanceof RateLimitException) {
      return "RateLimitError";
    }
    if (t instanceof NotFoundException) {
      return "NotFoundError";
    }
    if (t instanceof ServerException) {
      return "ServerError";
    }
    if (t instanceof APIException) {
      return "APIError";
    }
    if (t instanceof OrderStatusUnknownException) {
      return UNKNOWN;
    }
    if (t instanceof ResponseParseException) {
      return "ResponseParseError";
    }
    if (t instanceof RequestTimeoutException) {
      return "RequestTimeoutError";
    }
    if (t instanceof NetworkException) {
      return "NetworkError";
    }
    if (t instanceof RequestValidationException) {
      return "RequestValidationError";
    }
    if (t instanceof ConfigurationException) {
      return "ConfigurationError";
    }
    return null;
  }

  /**
   * The error object of a reply (live-driver.md, "Reply"). The type is the contract name of the
   * SDK's error; a refused argument is {@code ValueError}, and so is the SDK's own {@code
   * IllegalArgumentException} (the contract's {@code ValueError}) when nothing it could act on was
   * handed over: for a state-changing call no state-changing request (its reads may have gone out:
   * {@code place_sliced_order} reads the instrument before it refuses a plan), for a read no
   * request at all; anything else is {@code OrderStatusUnknownError} for a state-changing call (its
   * outcome is ambiguous) and {@code NetworkError} for a read. An error that says nothing was sent
   * ({@code ValueError}, {@code RequestValidationError}, {@code ConfigurationError}) after a
   * state-changing request was handed over is not believed: the outcome is unknown.
   */
  static Map<String, @Nullable Object> error(Throwable t, ErrorContext ctx) {
    Masker masker = ctx.masker();
    String named = contractName(t);
    String type;
    String message;
    if (t instanceof Unreplyable) {
      type = ctx.write() ? UNKNOWN : "NetworkError";
      message = masker.mask(t.getMessage());
    } else if (named != null) {
      type = named;
      message = masker.mask(t.getMessage());
    } else if (t instanceof ArgumentError
        || (t instanceof IllegalArgumentException
            && !(ctx.write() ? ctx.writeSent() : ctx.sentAny()))) {
      type = "ValueError";
      message = masker.mask(t.getMessage());
    } else {
      type = ctx.write() ? UNKNOWN : "NetworkError";
      message = masker.mask(t.getClass().getSimpleName() + ": " + t.getMessage());
    }
    if (ctx.write() && ctx.writeSent() && PRE_SEND.contains(type)) {
      message =
          masker.mask(
              type
                  + " after the request was handed over, so the outcome is unknown: "
                  + t.getMessage());
      type = UNKNOWN;
    }
    if (message.isEmpty()) {
      message = type;
    }
    Object raw = null;
    String emsg = null;
    Integer status = null;
    if (t instanceof APIException a && type.equals(named)) {
      raw = scrub(a.raw(), 0);
      emsg = a.emsg() == null ? null : masker.mask(a.emsg());
      status = a.httpStatus();
    } else if (t instanceof OrderStatusUnknownException u) {
      raw = bodyValue(u.body(), masker);
      status = u.httpStatus();
    } else if (t instanceof ResponseParseException p && type.equals(named)) {
      raw = bodyValue(p.body(), masker);
      status = p.httpStatus();
    }
    if (raw instanceof String text) {
      raw = masker.mask(text);
    }
    Map<String, @Nullable Object> out = new LinkedHashMap<>();
    out.put("type", type);
    out.put("message", message);
    out.put("stat", raw instanceof Map<?, ?> map && map.get("stat") instanceof String s ? s : null);
    out.put("emsg", emsg);
    out.put("http_status", status == null ? null : (long) status);
    out.put("raw", raw);
    out.put("sliced_result", null);
    out.put("fields", type.equals("RequestValidationError") ? fields(t) : List.of());
    if (type.equals("RateLimitError")) {
      // "sent": false only when the SDK's own limiter refused before anything went out (no status).
      out.put("sent", status != null);
    }
    if (ctx.method().equals("place_sliced_order")
        && t instanceof OrderStatusUnknownException u
        && u.slicedResult() != null) {
      try {
        out.put("sliced_result", ctx.partial().apply(u.slicedResult()));
      } catch (RuntimeException e) {
        out.put("type", UNKNOWN);
        out.put("message", "the partial sliced result could not be backed by its wire bodies");
      }
    }
    return out;
  }

  private static @Nullable Object bodyValue(@Nullable String body, Masker masker) {
    if (body == null) {
      return null;
    }
    try {
      return scrub(parse(body), 0);
    } catch (RuntimeException e) {
      return masker.mask(body);
    }
  }

  private static List<String> fields(Throwable t) {
    if (!(t instanceof RequestValidationException v)) {
      return List.of();
    }
    Set<String> names = new TreeSet<>();
    for (RequestValidationException.FieldError error : v.errors()) {
      if (!error.loc().isEmpty()) {
        List<String> parts = new ArrayList<>();
        for (Object part : error.loc()) {
          parts.add(String.valueOf(part));
        }
        names.add(String.join(".", parts));
      }
    }
    return List.copyOf(names);
  }

  /**
   * A reply that needs no allocation-heavy work: when even an error reply cannot be written (out of
   * memory), the outcome is still never a success.
   */
  static String fallbackReply(long id, boolean write) {
    return "{\"id\":"
        + id
        + ",\"error\":{\"type\":\""
        + (write ? UNKNOWN : "NetworkError")
        + "\",\"message\":\"the driver could not write its reply\",\"stat\":null,\"emsg\":null,"
        + "\"http_status\":null,\"raw\":null,\"sliced_result\":null,\"fields\":[]}}";
  }
}
