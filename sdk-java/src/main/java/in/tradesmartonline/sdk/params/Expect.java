package in.tradesmartonline.sdk.params;

/**
 * The shape of a successful response body that {@code request()} expects (sdk-behaviour.md §2.5,
 * §4.2): a JSON object (the default) or a JSON list.
 *
 * @since 2.1.0
 */
public enum Expect {
  /** A JSON object, such as {@code {"stat":"Ok",...}}. */
  OBJECT,
  /** A JSON list, such as the order book. */
  LIST
}
