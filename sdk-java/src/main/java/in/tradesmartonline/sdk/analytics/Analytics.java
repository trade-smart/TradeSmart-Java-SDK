package in.tradesmartonline.sdk.analytics;

import in.tradesmartonline.sdk.enums.Buildup;
import in.tradesmartonline.sdk.impl.types.Decimals;
import in.tradesmartonline.sdk.impl.types.DoubleText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Option-chain analytics (sdk-behaviour.md §11.1-11.3): the put-call ratio, max pain and the
 * open-interest buildup classification. Static functions only; every value is a {@code BigDecimal}.
 *
 * <p>Arithmetic uses 28 significant digits, half-even ({@link #CONTEXT}), the Python SDK's default
 * decimal context, so results match it digit for digit (for example the PCR {@code 1 / 3} is {@code
 * 0.3333333333333333333333333333}).
 *
 * @since 2.1.0
 */
public final class Analytics {

  /** The basis of {@link #buildupFromSnapshot(Map)}: the stream's previous close and OI. */
  private static final String SNAPSHOT_BASIS = "previous_close_and_previous_oi";

  /** 28 significant digits, half-even: the Python SDK's default decimal context. */
  private static final MathContext CONTEXT = new MathContext(28, RoundingMode.HALF_EVEN);

  private Analytics() {}

  /**
   * The put-call ratio by open interest (sdk-behaviour.md §11.1): {@code pcr(rows, "oi")}.
   *
   * @param rows the chain rows
   * @return Σ PE / Σ CE open interest, or {@code null} when Σ CE is zero
   * @throws NullPointerException when {@code rows} or a row is {@code null}
   */
  public static @Nullable BigDecimal pcr(List<ChainRow> rows) {
    return pcr(rows, "oi");
  }

  /**
   * The put-call ratio (sdk-behaviour.md §11.1): Σ PE / Σ CE of the rows' open interest ({@code by}
   * {@code "oi"}) or volume ({@code "volume"}). A missing value counts as zero; only the option
   * types {@code CE} and {@code PE}, exactly in upper case, count.
   *
   * @param rows the chain rows
   * @param by {@code "oi"} or {@code "volume"}
   * @return the ratio, or {@code null} when Σ CE is zero
   * @throws IllegalArgumentException when {@code by} is neither {@code "oi"} nor {@code "volume"}
   * @throws NullPointerException when {@code rows} or a row is {@code null}
   */
  public static @Nullable BigDecimal pcr(List<ChainRow> rows, @Nullable String by) {
    boolean oi = "oi".equals(by);
    if (!oi && !"volume".equals(by)) {
      throw new IllegalArgumentException(
          "by must be 'oi' or 'volume', not " + (by == null ? "null" : "'" + by + "'"));
    }
    Objects.requireNonNull(rows, "rows");
    BigDecimal puts = BigDecimal.ZERO;
    BigDecimal calls = BigDecimal.ZERO;
    for (ChainRow row : rows) {
      BigDecimal value = oi ? row.openInterest() : row.volume();
      BigDecimal amount = value == null ? BigDecimal.ZERO : value;
      if ("PE".equals(row.optionType())) {
        puts = puts.add(amount, CONTEXT);
      } else if ("CE".equals(row.optionType())) {
        calls = calls.add(amount, CONTEXT);
      }
    }
    if (calls.signum() == 0) {
      return null;
    }
    return puts.divide(calls, CONTEXT);
  }

  /**
   * The max pain (sdk-behaviour.md §11.2): of the distinct strikes of the rows (numerically equal
   * strikes are one candidate, kept as first seen), the one with the least total payout to option
   * buyers, Σ CE {@code oi · max(0, s − K)} + Σ PE {@code oi · max(0, K − s)}, a missing open
   * interest counting as zero. Ties go to the lowest strike.
   *
   * @param rows the chain rows
   * @return the strike and every candidate's payout, or {@code null} when no row has an open
   *     interest
   * @throws NullPointerException when {@code rows} or a row is {@code null}
   */
  public static @Nullable MaxPain maxPain(List<ChainRow> rows) {
    Objects.requireNonNull(rows, "rows");
    if (rows.stream().allMatch(r -> r.openInterest() == null)) {
      return null;
    }
    TreeSet<BigDecimal> strikes = new TreeSet<>();
    for (ChainRow row : rows) {
      strikes.add(row.strike()); // a numerically equal strike already present stays
    }
    Map<BigDecimal, BigDecimal> payouts = new LinkedHashMap<>();
    BigDecimal best = null;
    BigDecimal bestPayout = null;
    for (BigDecimal s : strikes) { // ascending, so the first minimum is the lowest strike
      BigDecimal total = BigDecimal.ZERO;
      for (ChainRow row : rows) {
        BigDecimal oi = row.openInterest() == null ? BigDecimal.ZERO : row.openInterest();
        BigDecimal intrinsic;
        if ("CE".equals(row.optionType())) {
          intrinsic = s.subtract(row.strike(), CONTEXT);
        } else if ("PE".equals(row.optionType())) {
          intrinsic = row.strike().subtract(s, CONTEXT);
        } else {
          continue;
        }
        total = total.add(oi.multiply(intrinsic.max(BigDecimal.ZERO), CONTEXT), CONTEXT);
      }
      payouts.put(s, total);
      if (bestPayout == null || total.compareTo(bestPayout) < 0) {
        best = s;
        bestPayout = total;
      }
    }
    return new MaxPain(Objects.requireNonNull(best), payouts);
  }

  /**
   * Classifies a price and open-interest move (sdk-behaviour.md §11.3): price up with OI up is
   * {@code LONG_BUILDUP}, price up with OI down {@code SHORT_COVERING}, price down with OI up
   * {@code SHORT_BUILDUP}, price down with OI down {@code LONG_UNWINDING}; a zero, missing or
   * non-finite value in either is {@code NEUTRAL}.
   *
   * @param priceChange the price change ({@code BigDecimal}, {@code Double}, {@code Long}, any
   *     {@code Number}), or {@code null}
   * @param oiChange the open-interest change, or {@code null}
   * @return the buildup state
   */
  public static Buildup classifyBuildup(@Nullable Number priceChange, @Nullable Number oiChange) {
    int price = sign(priceChange);
    int oi = sign(oiChange);
    if (price == 0 || oi == 0) {
      return Buildup.NEUTRAL;
    }
    if (price > 0) {
      return oi > 0 ? Buildup.LONG_BUILDUP : Buildup.SHORT_COVERING;
    }
    return oi > 0 ? Buildup.SHORT_BUILDUP : Buildup.LONG_UNWINDING;
  }

  /**
   * Classifies a stream {@code snapshot()} (sdk-behaviour.md §11.3): price change {@code lp − c},
   * open-interest change {@code oi − poi}, basis {@code previous_close_and_previous_oi}. A value
   * that is absent, {@code null}, a {@code Boolean}, blank, not a number or not finite counts as
   * missing, and a change with a missing side is {@code null}; other keys are ignored.
   *
   * @param snapshot the snapshot, by wire key; values are strings or numbers
   * @return the reading
   * @throws NullPointerException when {@code snapshot} is {@code null}
   */
  public static BuildupReading buildupFromSnapshot(Map<String, ?> snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    BigDecimal priceChange = difference(snapshot.get("lp"), snapshot.get("c"));
    BigDecimal oiChange = difference(snapshot.get("oi"), snapshot.get("poi"));
    return new BuildupReading(
        classifyBuildup(priceChange, oiChange), priceChange, oiChange, SNAPSHOT_BASIS);
  }

  /** {@code a − b}, or {@code null} when either is missing or the difference overflows. */
  private static @Nullable BigDecimal difference(@Nullable Object a, @Nullable Object b) {
    BigDecimal left = decimal(a);
    BigDecimal right = decimal(b);
    if (left == null || right == null) {
      return null;
    }
    try {
      return left.subtract(right, CONTEXT);
    } catch (ArithmeticException e) {
      // Only a caller's own BigDecimal can get here (parsed text keeps its exponent within
      // ±1000): a scale gap beyond the BigDecimal range is unusable, so missing.
      return null;
    }
  }

  /**
   * A snapshot value as a finite decimal, or {@code null} when it is missing or unparseable: a
   * {@code Double} is its shortest decimal (as Python's {@code str(float)}, on every JDK), a {@code
   * Float} its {@code Float.toString}, anything else its text in the SDK's decimal grammar (ASCII
   * digits, no {@code _}, an exponent within ±1000; surrounding whitespace as Python's {@code
   * str.strip()} defines it).
   */
  private static @Nullable BigDecimal decimal(@Nullable Object value) {
    if (value == null || value instanceof Boolean) {
      return null;
    }
    if (value instanceof BigDecimal d) {
      return d;
    }
    if (value instanceof Double d) {
      return Double.isFinite(d) ? DoubleText.shortest(d) : null;
    }
    if (value instanceof Float f && !Float.isFinite(f)) {
      return null;
    }
    String text = value.toString();
    if (Whitespace.isBlank(text)) {
      return null;
    }
    try {
      return Decimals.parse(text);
    } catch (NumberFormatException e) {
      return null; // junk, NaN, Infinity, '_', non-ASCII digits, an exponent beyond ±1000
    }
  }

  /** The sign of a number: {@code 0} when it is zero, missing or not finite. */
  private static int sign(@Nullable Number value) {
    if (value == null) {
      return 0;
    }
    if (value instanceof BigDecimal d) {
      return d.signum();
    }
    if (value instanceof BigInteger i) {
      return i.signum();
    }
    if (value instanceof Long
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte) {
      return Long.signum(value.longValue());
    }
    if (value instanceof Double || value instanceof Float) {
      double d = value.doubleValue();
      return Double.isFinite(d) ? (int) Math.signum(d) : 0;
    }
    BigDecimal d = decimal(value);
    return d == null ? 0 : d.signum();
  }
}
