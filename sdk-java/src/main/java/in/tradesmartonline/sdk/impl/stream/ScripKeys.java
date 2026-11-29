package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.RequestValidationException.FieldError;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.stream.ScripKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The instruments argument of the stream (sdk-behaviour.md §2.6, §9.2; vectors {@code
 * scrip_keys.json}): one {@code "EXCH|TOKEN"} string, one {@link ScripKey}, or a {@code List} of
 * them. The exchange is trimmed (as Python's {@code str.strip()}), accepted in any case and must be
 * a known {@link Exchange}; the token must be non-empty without {@code |}, {@code #} or whitespace
 * (Python's {@code str.isspace()}). Duplicates are removed, the first kept, and the order is kept.
 *
 * <p>Every refusal is a {@link RequestValidationException} with one entry whose {@code loc} is
 * {@code ["instruments", <index>]}, type {@code value_error}, and whose text never holds a value.
 */
public final class ScripKeys {

  /** The reason for an argument that is neither an instrument nor a list of them. */
  static final String NOT_INSTRUMENTS =
      "expected 'EXCH|TOKEN', (exchange, token) or a list of them";

  private ScripKeys() {}

  /**
   * The keys of an instruments argument, validated, de-duplicated (the first kept) and in order.
   *
   * @param instruments a {@code String}, a {@link ScripKey} or a {@code List} of them
   * @return the keys (unmodifiable; empty for an empty list)
   * @throws RequestValidationException for any other argument or an invalid item
   */
  public static List<ScripKey> parse(@Nullable Object instruments) {
    List<?> items;
    if (instruments instanceof String || instruments instanceof ScripKey) {
      items = List.of(instruments);
    } else if (instruments instanceof List<?> list) {
      items = list;
    } else {
      throw invalid(0, NOT_INSTRUMENTS);
    }
    Map<String, ScripKey> keys = new LinkedHashMap<>();
    int index = 0;
    for (Object item : items) {
      ScripKey key = item(item, index);
      keys.putIfAbsent(key.toString(), key);
      index++;
    }
    return List.copyOf(keys.values());
  }

  /**
   * Exactly one instrument (sdk-behaviour.md §9.3, {@code snapshot(key)}).
   *
   * @param instrument an {@code "EXCH|TOKEN"} string or a {@link ScripKey}
   * @return the key
   * @throws RequestValidationException for a list, any other argument, or an invalid key
   */
  public static ScripKey one(@Nullable Object instrument) {
    if (instrument instanceof String text) {
      return parseKey(text, 0);
    }
    if (instrument instanceof ScripKey key) {
      return key;
    }
    throw invalid(0, "expected one instrument");
  }

  /**
   * Parses {@code "EXCH|TOKEN"} (split at the first {@code |}) for item {@code index}.
   *
   * @throws RequestValidationException naming {@code instruments.<index>} when invalid
   */
  public static ScripKey parseKey(String text, int index) {
    int at = text.indexOf('|');
    if (at < 0) {
      throw invalid(index, "expected EXCH|TOKEN");
    }
    String exchange = checkedExchange(text.substring(0, at), index);
    String token = text.substring(at + 1);
    checkToken(token, index);
    return new ScripKey(exchange, token);
  }

  /**
   * The wire code of a known exchange given in any case and with surrounding whitespace.
   *
   * @throws RequestValidationException naming {@code instruments.<index>} for an unknown exchange
   *     (or a {@code null})
   */
  public static String checkedExchange(@Nullable String exchange, int index) {
    if (exchange == null) {
      throw invalid(index, "exchange and token must be strings");
    }
    Exchange known = Exchange.of(exchange);
    if (!known.isKnown()) {
      throw invalid(index, "unknown exchange");
    }
    return known.wire();
  }

  /**
   * Checks a token: non-empty, without {@code |}, {@code #} or whitespace. A lone surrogate is
   * refused too: it cannot be sent as UTF-8 (the SDK's JSON writer refuses it).
   *
   * @throws RequestValidationException naming {@code instruments.<index>} otherwise
   */
  public static void checkToken(@Nullable String token, int index) {
    if (token == null) {
      throw invalid(index, "exchange and token must be strings");
    }
    if (token.isEmpty()) {
      throw invalid(index, "invalid token");
    }
    // By code point: a surrogate pair is one supplementary character (never whitespace), so only
    // a lone surrogate is left in the surrogate range.
    boolean bad =
        token
            .codePoints()
            .anyMatch(
                c ->
                    c == '|'
                        || c == '#'
                        || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
                        || (Character.isBmpCodePoint(c) && Whitespace.isSpace((char) c)));
    if (bad) {
      throw invalid(index, "invalid token");
    }
  }

  /**
   * The refusal of item {@code index}: {@code loc} {@code ["instruments", index]}, type {@code
   * value_error}, the reason as {@code msg}, and the contract's message {@code "Invalid request
   * parameters: instruments.<index> (<reason>)"} (§2.6). Every reason is a fixed text.
   */
  static RequestValidationException invalid(int index, String reason) {
    return new RequestValidationException(
        List.of(new FieldError(List.of("instruments", index), reason, "value_error")), reason);
  }

  private static ScripKey item(@Nullable Object item, int index) {
    if (item instanceof String text) {
      return parseKey(text, index);
    }
    if (item instanceof ScripKey key) {
      return key;
    }
    throw invalid(index, "expected 'EXCH|TOKEN' or (exchange, token)");
  }
}
