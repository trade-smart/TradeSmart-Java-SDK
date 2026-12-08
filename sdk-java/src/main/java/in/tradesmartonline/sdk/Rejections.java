package in.tradesmartonline.sdk;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Classifies the reason text of a refusal (sdk-behaviour.md §4.2.2). The same classifier the SDK
 * uses to raise {@link in.tradesmartonline.sdk.errors.PriceBandException}; use it on an order's
 * {@code rejreason} from the order book or on any message, where no exception is raised.
 *
 * <p>Only observed texts are classified. Today that is one kind, {@link #PRICE_BAND}.
 *
 * @since 2.2.0
 */
public final class Rejections {

  /** The kind of a price-band refusal (an LPP range or a circuit limit). */
  public static final String PRICE_BAND = "price_band";

  /** The markers of {@link #PRICE_BAND}, in upper case. */
  private static final List<String> PRICE_BAND_MARKERS =
      List.of("LPP RANGE", "BEYOND LPP LIMIT", "CHECK CIRCUIT LIMIT", "BEYOND CIRCUIT LIMITS");

  private Rejections() {}

  /**
   * The kind of a refusal text.
   *
   * <p>A text is {@link #PRICE_BAND} when it contains one of the markers {@code LPP RANGE}, {@code
   * BEYOND LPP LIMIT}, {@code CHECK CIRCUIT LIMIT} or {@code BEYOND CIRCUIT LIMITS}. Letter case is
   * ignored for the ASCII letters {@code a} to {@code z} only: every other character matches only
   * itself, so a look-alike such as the dotless i never matches. Never throws.
   *
   * @param text a refusal text such as an {@code emsg} or a {@code rejreason}, or {@code null}
   * @return {@link #PRICE_BAND}, or {@code null} for no known kind (also for {@code null} or empty
   *     text)
   */
  public static @Nullable String kind(@Nullable String text) {
    if (text == null || text.isEmpty()) {
      return null;
    }
    String folded = upperAscii(text);
    for (String marker : PRICE_BAND_MARKERS) {
      if (folded.contains(marker)) {
        return PRICE_BAND;
      }
    }
    return null;
  }

  /** {@code a}-{@code z} to {@code A}-{@code Z}; every other char unchanged (never Unicode). */
  private static String upperAscii(String text) {
    char[] chars = text.toCharArray();
    for (int i = 0; i < chars.length; i++) {
      char c = chars[i];
      if (c >= 'a' && c <= 'z') {
        chars[i] = (char) (c - ('a' - 'A'));
      }
    }
    return new String(chars);
  }
}
