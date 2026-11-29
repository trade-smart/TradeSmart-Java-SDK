package in.tradesmartonline.sdk.impl.call;

import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The per-endpoint success words (sdk-behaviour.md §4.2.1). Not API.
 *
 * <p>The three GTT and three OCO writes succeed on their word compared ignoring letter case only
 * (as Python's {@code casefold()} on both sides; nothing trimmed or normalised) and need a
 * non-blank string {@code al_id}; both cancels succeed on the observed {@code OI deleted} (owner
 * decision 2026-11-18: the documented {@code Oi delete success} is unknown). {@code Invalid Oi}
 * (same comparison) on the GTT and OCO modify and cancel is a definite failure. The three iceberg
 * writes succeed on the string {@code true}, exact; every other endpoint succeeds only on {@code
 * Ok}, exact. Endpoint names are the canonical spellings (such as {@code PlaceGTTOrder}).
 */
public final class SuccessWords {

  /** The success word of every endpoint that does not answer {@code Ok}. */
  private static final Map<String, String> WORDS =
      Map.of(
          "PlaceGTTOrder", "Oi created",
          "ModifyGTTOrder", "Oi replaced",
          "CancelGTTOrder", "OI deleted",
          "PlaceOCOOrder", "OI created",
          "ModifyOCOOrder", "OI replaced",
          "CancelOCOOrder", "OI deleted",
          "PlaceIceBergOrder", "true",
          "ModifyIceBergOrder", "true",
          "CancelIceBergOrder", "true");

  /** The GTT and OCO writes: word compared ignoring case, {@code al_id} required. */
  private static final Set<String> ALERT_WRITES =
      Set.of(
          "PlaceGTTOrder",
          "ModifyGTTOrder",
          "CancelGTTOrder",
          "PlaceOCOOrder",
          "ModifyOCOOrder",
          "CancelOCOOrder");

  /** The writes on which {@link #INVALID_OI} is a definite failure. */
  private static final Set<String> INVALID_OI_WRITES =
      Set.of("ModifyGTTOrder", "CancelGTTOrder", "ModifyOCOOrder", "CancelOCOOrder");

  /** The definite-failure {@code stat} of {@link #INVALID_OI_WRITES}, and the error's message. */
  public static final String INVALID_OI = "Invalid Oi";

  /** The iceberg writes: {@code false} is a definite failure for these names only. */
  private static final Set<String> ICEBERG_WRITES =
      Set.of("PlaceIceBergOrder", "ModifyIceBergOrder", "CancelIceBergOrder");

  private static final String OK = "Ok";

  /** The field a GTT or OCO write's success reply must carry as a non-blank string. */
  private static final String ALERT_ACK_FIELD = "al_id";

  private SuccessWords() {}

  /**
   * Whether {@code stat} is the endpoint's success word. A {@code stat} that is not a string (a
   * JSON boolean, a number, {@code null}) never matches. This is the word alone: the GTT and OCO
   * {@code al_id} and {@code emsg} conditions are checked by the classifier.
   */
  public static boolean isSuccess(String endpoint, @Nullable Object stat) {
    if (!(stat instanceof String text)) {
      return false;
    }
    String word = WORDS.getOrDefault(endpoint, OK);
    if (ALERT_WRITES.contains(endpoint)) {
      return fold(text).equals(fold(word));
    }
    return text.equals(word);
  }

  /**
   * Whether {@code stat} is the endpoint's definite-failure word (§4.2.1): {@code Invalid Oi},
   * letter case ignored as for the success words, nothing trimmed, on {@code ModifyGTTOrder},
   * {@code CancelGTTOrder}, {@code ModifyOCOOrder} and {@code CancelOCOOrder} only. A {@code stat}
   * that is not a string never matches.
   */
  public static boolean isFailureWord(String endpoint, @Nullable Object stat) {
    return stat instanceof String text
        && INVALID_OI_WRITES.contains(endpoint)
        && fold(text).equals(fold(INVALID_OI));
  }

  /** Whether the endpoint has its own success word (the GTT, OCO and iceberg writes). */
  public static boolean hasOwnWords(String endpoint) {
    return WORDS.containsKey(endpoint);
  }

  /** The field a success reply must carry as a non-blank string ({@code al_id}), or null. */
  public static @Nullable String ackField(String endpoint) {
    return ALERT_WRITES.contains(endpoint) ? ALERT_ACK_FIELD : null;
  }

  /** Whether {@code false} is a definite failure of the endpoint (the iceberg writes). */
  public static boolean isIcebergWrite(String endpoint) {
    return ICEBERG_WRITES.contains(endpoint);
  }

  /** The read that tells what an ambiguous call did: {@code pending_gtts()} or {@code orders()}. */
  public static String checkHint(String endpoint) {
    return ALERT_WRITES.contains(endpoint) ? "pending_gtts()" : "orders()";
  }

  /**
   * Case folding for comparing against an ASCII word: equal to Python's {@code str.casefold()}
   * whenever that result is ASCII. ASCII letters are lower-cased and the non-ASCII characters whose
   * Python case fold is pure ASCII expand (found by scanning every code point in Python 3.12: the
   * sharp s in both cases, the long s, the Kelvin sign and the ff/fi/fl/ffi/ffl/st ligatures). Any
   * other character is kept: its Python fold is not ASCII, so it cannot match either way. Not a
   * general Unicode case fold.
   */
  static String fold(String text) {
    StringBuilder out = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case 'ß', 'ẞ' -> out.append("ss");
        case 'ſ' -> out.append('s');
        case 'K' -> out.append('k');
        case 'ﬀ' -> out.append("ff");
        case 'ﬁ' -> out.append("fi");
        case 'ﬂ' -> out.append("fl");
        case 'ﬃ' -> out.append("ffi");
        case 'ﬄ' -> out.append("ffl");
        case 'ﬅ', 'ﬆ' -> out.append("st");
        default -> out.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
      }
    }
    return out.toString();
  }
}
