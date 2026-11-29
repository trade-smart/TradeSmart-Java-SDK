package in.tradesmartonline.sdk.impl.slicing;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.models.SecurityInfo;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The checks and the plan of a sliced order (sdk-behaviour.md §5.7; Python {@code _slicing.py}):
 * pure functions, no I/O. Quantities are in trade units on every exchange, MCX included (a whole
 * multiple of the lot size); the freeze quantity ({@code GetSecurityInfo} {@code frzqty}) and the
 * lot size are in the same units. A refusal is {@link IllegalArgumentException} (Python's {@code
 * ValueError}) unless stated; no message names a symbol or a price (§13). Not API.
 */
public final class SlicePlanner {

  /** The default {@code max_slices}. */
  public static final int DEFAULT_MAX_SLICES = 25;

  /** The orders rate group (§3.4). */
  private static final String ORDERS = "place_order";

  private SlicePlanner() {}

  /**
   * A script-master contract: its {@code Token} and {@code LotSize}.
   *
   * @param token the token, trimmed
   * @param lotSize the lot size, at least 1
   */
  public record Contract(String token, long lotSize) {}

  // ------------------------------------------------------------------ the plan

  /**
   * The largest quantity one slice may carry: {@code floor(frzqty / lot) * lot} (a slice may equal
   * {@code frzqty}). {@code maxSliceQuantity} lowers it, never raises it, and must be a whole
   * number of lots. A freeze quantity of {@code null} or at most 0 is unknown: {@code
   * maxSliceQuantity} is then required.
   *
   * @param lotSize the lot size
   * @param freezeQuantity the freeze quantity, or {@code null}
   * @param maxSliceQuantity the caller's cap, or {@code null}
   * @return the largest slice
   * @throws IllegalArgumentException for an invalid argument, an unknown freeze quantity without a
   *     cap, or a largest slice below one lot
   */
  public static long maxSliceSize(
      long lotSize, @Nullable Long freezeQuantity, @Nullable Long maxSliceQuantity) {
    if (lotSize < 1) {
      throw new IllegalArgumentException("lot size must be at least 1, got " + lotSize);
    }
    Long cap = maxSliceQuantity == null ? null : positive(maxSliceQuantity, "max_slice_quantity");
    if (cap != null && cap % lotSize != 0) {
      throw new IllegalArgumentException(
          "max_slice_quantity "
              + cap
              + " is not a whole number of lots (lot size "
              + lotSize
              + ")");
    }
    if (freezeQuantity == null || freezeQuantity <= 0) {
      if (cap == null) {
        throw new IllegalArgumentException(
            "freeze quantity unknown for this contract: pass maxSliceQuantity");
      }
      return cap;
    }
    long lots = freezeQuantity / lotSize;
    if (lots < 1) {
      throw new IllegalArgumentException(
          "freeze quantity " + freezeQuantity + " is below one lot (lot size " + lotSize + ")");
    }
    long largest = lots * lotSize;
    return cap == null ? largest : Math.min(largest, cap);
  }

  /**
   * Splits {@code quantity} into slices: as many full slices as fit, then the remainder. A quantity
   * at or below the largest slice is one slice.
   *
   * @param quantity the quantity, a whole number of lots
   * @param lotSize the lot size
   * @param freezeQuantity the freeze quantity, or {@code null}
   * @param maxSliceQuantity the caller's cap, or {@code null}
   * @param maxSlices the most slices allowed
   * @return the slices, in order (unmodifiable)
   * @throws IllegalArgumentException for an invalid argument, a slice size that cannot be found
   *     ({@link #maxSliceSize}) or more slices than {@code maxSlices}
   */
  public static List<Long> plan(
      long quantity,
      long lotSize,
      @Nullable Long freezeQuantity,
      @Nullable Long maxSliceQuantity,
      int maxSlices) {
    positive(quantity, "quantity");
    positive(maxSlices, "max_slices");
    long size = maxSliceSize(lotSize, freezeQuantity, maxSliceQuantity);
    if (quantity % lotSize != 0) {
      throw new IllegalArgumentException(
          "quantity " + quantity + " is not a whole number of lots (lot size " + lotSize + ")");
    }
    long full = quantity / size;
    long remainder = quantity % size;
    long count = full + (remainder == 0 ? 0 : 1);
    if (count > maxSlices) {
      throw new IllegalArgumentException(
          "quantity "
              + quantity
              + " needs "
              + count
              + " slices of at most "
              + size
              + ", more than max_slices="
              + maxSlices
              + "; pass maxSlices("
              + count
              + ") or more to allow it");
    }
    List<Long> slices = new ArrayList<>(Collections.nCopies((int) full, size));
    if (remainder != 0) {
      slices.add(remainder);
    }
    return List.copyOf(slices);
  }

  // ------------------------------------------------------------------ checks before any request

  /**
   * Refuses bad sizes and a missing trading symbol before any request.
   *
   * @param quantity the quantity
   * @param maxSliceQuantity the cap, or {@code null}
   * @param maxSlices the most slices allowed
   * @param tradingsymbol the trading symbol
   * @throws IllegalArgumentException when one is invalid
   */
  public static void checkArguments(
      @Nullable Long quantity,
      @Nullable Long maxSliceQuantity,
      int maxSlices,
      @Nullable String tradingsymbol) {
    if (quantity == null) {
      throw new IllegalArgumentException("quantity must be an integer of at least 1, got none");
    }
    positive(quantity, "quantity");
    positive(maxSlices, "max_slices");
    if (maxSliceQuantity != null) {
      positive(maxSliceQuantity, "max_slice_quantity");
    }
    if (tradingsymbol == null || tradingsymbol.isBlank()) {
      throw new IllegalArgumentException("tradingsymbol must be a non-empty string");
    }
  }

  /**
   * The script-master row's {@code Token} and {@code LotSize}.
   *
   * @param row the row, or {@code null} when there is none
   * @param exchange the exchange code (for the message)
   * @return the contract
   * @throws IllegalArgumentException without a row, a token or a whole lot size of at least 1
   */
  public static Contract contract(@Nullable Map<String, String> row, String exchange) {
    if (row == null) {
      throw new IllegalArgumentException(
          "the trading symbol is not in the " + exchange + " script master");
    }
    String token = row.getOrDefault("Token", "").strip();
    String text = row.getOrDefault("LotSize", "").strip();
    long lot = 0;
    try {
      BigDecimal number = new BigDecimal(text);
      if (number.signum() > 0 && number.stripTrailingZeros().scale() <= 0) {
        lot = number.longValueExact();
      }
    } catch (NumberFormatException | ArithmeticException notWhole) {
      lot = 0;
    }
    if (token.isEmpty() || lot < 1) {
      throw new IllegalArgumentException(
          "the trading symbol has no usable token or lot size in the "
              + exchange
              + " script master");
    }
    return new Contract(token, lot);
  }

  /**
   * The freeze quantity of {@code securityInfo()} ({@code null} when blank; one that is not an
   * integer already failed the read with {@code ResponseParseException}). Its lot size ({@code
   * ls}), when present, must equal the script master's.
   *
   * @param info the security info
   * @param lotSize the script master's lot size
   * @return the freeze quantity, or {@code null}
   * @throws IllegalArgumentException when the lot sizes differ (stale data)
   */
  public static @Nullable Long freezeQuantity(SecurityInfo info, long lotSize) {
    Long ls = info.lotSize();
    if (ls != null && ls != lotSize) {
      throw new IllegalArgumentException(
          "lot size differs: securityInfo() says "
              + ls
              + ", the script master "
              + lotSize
              + " (stale data; refresh with downloadInstruments and force(true))");
    }
    return info.frzqty();
  }

  /**
   * {@code disclosedQuantity} may not exceed the smallest slice.
   *
   * @param disclosedQuantity the disclosed quantity, or {@code null}
   * @param slices the slices
   * @throws IllegalArgumentException when it does
   */
  public static void checkDisclosedQuantity(@Nullable Long disclosedQuantity, List<Long> slices) {
    long smallest = Collections.min(slices);
    if (disclosedQuantity != null && disclosedQuantity > smallest) {
      throw new IllegalArgumentException(
          "disclosed_quantity "
              + disclosedQuantity
              + " is larger than the smallest slice "
              + smallest);
    }
  }

  /**
   * Refuses slices the client-side order limiter (§3.4) would always stop part-way: more than
   * {@code order_rate_limit_per_minute}, or more than {@code order_rate_limit_per_second} while
   * {@code rate_limit_mode} is {@code raise} or {@code order_rate_limit_max_wait} is below 1.0.
   *
   * @param sliceCount the number of slices
   * @param config the client's configuration
   * @throws ConfigurationException when they would be stopped; nothing was sent
   */
  public static void checkOrderRateFit(int sliceCount, ClientConfig config) {
    int perMinute = config.orderRateLimitPerMinute();
    if (sliceCount > perMinute) {
      throw new ConfigurationException(
          "placeSlicedOrder: "
              + sliceCount
              + " slices are more than order_rate_limit_per_minute="
              + perMinute
              + ", so the client-side rate limit could never send them all within one minute;"
              + " nothing was sent. Raise order_rate_limit_per_minute (at most 600) or send fewer"
              + " slices");
    }
    int perSecond = config.orderRateLimitPerSecond();
    if (sliceCount <= perSecond) {
      return;
    }
    String reason;
    if ("raise".equals(config.rateLimitMode())) {
      reason = "rate_limit_mode=\"raise\" never waits for the next second";
    } else if (config.orderRateLimitMaxWait() < 1.0) {
      reason =
          "order_rate_limit_max_wait="
              + config.orderRateLimitMaxWait()
              + " is below the 1 second window";
    } else {
      return;
    }
    throw new ConfigurationException(
        "placeSlicedOrder: "
            + sliceCount
            + " slices are more than order_rate_limit_per_second="
            + perSecond
            + " and "
            + reason
            + ", so the client-side rate limit would stop the order after "
            + perSecond
            + " slices; nothing was sent. Use rate_limit_mode=\"wait\" with"
            + " order_rate_limit_max_wait of at least 1.0, or send fewer slices");
  }

  /**
   * Refuses slices the current minute has no room for: {@code rate_limit_mode} {@code raise} never
   * waits, and a wait above {@code order_rate_limit_max_wait} is longer than the limiter would
   * wait, so the order would stop part-way.
   *
   * @param wait the wait until every slice fits the per-minute window, or {@code null} for never
   * @param config the client's configuration
   * @throws RateLimitException ({@code endpoint} {@code PlaceOrder}, no HTTP status, {@code
   *     retryAfter} the wait) when there is no room; nothing was sent
   */
  public static void checkOrderRoom(@Nullable Duration wait, ClientConfig config) {
    if (wait != null && (wait.isZero() || wait.isNegative())) {
      return;
    }
    double maxWait = config.orderRateLimitMaxWait();
    boolean tooLong = wait == null || wait.toNanos() > maxWait * 1e9;
    if ("raise".equals(config.rateLimitMode()) || tooLong) {
      throw new RateLimitException(
          "client-side rate limit for "
              + ORDERS
              + " ("
              + config.orderRateLimitPerMinute()
              + " per minute)",
          "PlaceOrder",
          null,
          null,
          null,
          null,
          wait);
    }
  }

  private static long positive(long value, String name) {
    if (value < 1) {
      throw new IllegalArgumentException(name + " must be an integer of at least 1, got " + value);
    }
    return value;
  }
}
