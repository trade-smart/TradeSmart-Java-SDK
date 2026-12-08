package in.tradesmartonline.sdk.impl.wire;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Endpoint names for the low-level {@code request()} (contract §2.5): the name rules that keep the
 * safety and rate-limit guards from being bypassed by another spelling.
 */
public final class RequestNames {

  /**
   * The orders rate group (§3.4): {@code PlaceOrder}, {@code PlaceMultiOrder}, {@code ModifyOrder},
   * {@code CancelOrder} and {@code ExitSNOOrder} share one client-side order limit. GTT, OCO and
   * iceberg calls are not in it. Named {@code place_order} before 2026-12-05.
   */
  public static final String ORDERS_GROUP = "orders";

  /** The rate group of {@code GetQuotes} and {@code GetQuotesMultiple}. */
  public static final String QUOTES_GROUP = "quotes";

  /** The rate group of {@code TPSeries}. */
  public static final String TPSERIES_GROUP = "tpseries";

  /**
   * The rate group of {@code GetOptionChain}: a fixed limit, not a {@code ClientConfig} setting.
   */
  public static final String OPTION_CHAIN_GROUP = "option_chain";

  /** The names that change state or credentials: never retried, whatever the caller's flag. */
  private static final Set<String> STATE_CHANGING =
      Set.of(
          "PlaceOrder",
          "PlaceMultiOrder",
          "ModifyOrder",
          "CancelOrder",
          "ExitSNOOrder",
          "GenAcsTok",
          "PlaceGTTOrder",
          "ModifyGTTOrder",
          "CancelGTTOrder",
          "PlaceOCOOrder",
          "ModifyOCOOrder",
          "CancelOCOOrder",
          "PlaceIceBergOrder",
          "ModifyIceBergOrder",
          "CancelIceBergOrder");

  private static final Map<String, String> RATE_GROUPS =
      Map.of(
          "PlaceOrder", ORDERS_GROUP,
          "PlaceMultiOrder", ORDERS_GROUP,
          "ModifyOrder", ORDERS_GROUP,
          "CancelOrder", ORDERS_GROUP,
          "ExitSNOOrder", ORDERS_GROUP,
          "GetQuotes", QUOTES_GROUP,
          "GetQuotesMultiple", QUOTES_GROUP,
          "TPSeries", TPSERIES_GROUP,
          "GetOptionChain", OPTION_CHAIN_GROUP);

  /** The documented spelling of every name the guards know, keyed in lower case. */
  private static final Map<String, String> CANONICAL = canonicalSpellings();

  private static final Pattern NAME = Pattern.compile("[A-Za-z]+");

  private RequestNames() {}

  /**
   * What the guards know about one endpoint name.
   *
   * @param endpoint the name to send: the documented spelling of a known name, else the trimmed
   *     name as given
   * @param stateChanging whether the name itself is state-changing (a caller may still mark any
   *     call state-changing)
   * @param rateGroup {@code "orders"}, {@code "quotes"}, {@code "tpseries"}, {@code "option_chain"}
   *     ({@code GetOptionChain}), or {@code null} for no client-side limit
   */
  public record CanonicalName(String endpoint, boolean stateChanging, @Nullable String rateGroup) {}

  /**
   * Normalises a {@code request()} endpoint name: surrounding whitespace (Python's {@code strip()})
   * and then surrounding slashes are removed, the rest must be ASCII letters only, and a known name
   * matches case-insensitively and takes its documented spelling ({@code " /placeorder/ "} → {@code
   * PlaceOrder}); any other name is kept as given ({@code limits} stays {@code limits}).
   *
   * @throws ConfigurationException when the name is not ASCII letters only after trimming; the
   *     message does not repeat the name
   */
  public static CanonicalName canonical(String endpoint) {
    String name = stripSlashes(Whitespace.strip(endpoint));
    if (!NAME.matcher(name).matches()) {
      throw new ConfigurationException(
          "endpoint must be a TradeSmart endpoint name made of ASCII letters only "
              + "(for example 'Limits'), without slashes, dots or spaces");
    }
    String known = CANONICAL.get(name.toLowerCase(Locale.ROOT));
    String canonical = known != null ? known : name;
    return new CanonicalName(
        canonical, STATE_CHANGING.contains(canonical), RATE_GROUPS.get(canonical));
  }

  /**
   * Whether {@code endpoint}, in its documented spelling, is one of the names that change state or
   * credentials (never retried, whatever the caller's flag).
   *
   * @param endpoint a canonical name, such as {@code PlaceOrder}
   * @return true for the state-changing names
   */
  public static boolean isStateChanging(String endpoint) {
    return STATE_CHANGING.contains(endpoint);
  }

  /** {@code text} without leading and trailing {@code /} (Python's {@code strip("/")}). */
  private static String stripSlashes(String text) {
    int start = 0;
    int end = text.length();
    while (start < end && text.charAt(start) == '/') {
      start++;
    }
    while (end > start && text.charAt(end - 1) == '/') {
      end--;
    }
    return text.substring(start, end);
  }

  private static Map<String, String> canonicalSpellings() {
    Map<String, String> spellings = new HashMap<>();
    for (String name : STATE_CHANGING) {
      spellings.put(name.toLowerCase(Locale.ROOT), name);
    }
    for (String name : RATE_GROUPS.keySet()) {
      spellings.put(name.toLowerCase(Locale.ROOT), name);
    }
    return Map.copyOf(spellings);
  }
}
