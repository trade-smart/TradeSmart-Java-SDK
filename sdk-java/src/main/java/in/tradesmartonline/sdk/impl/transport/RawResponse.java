package in.tradesmartonline.sdk.impl.transport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * An HTTP response as received, whatever its status (the body is always classified, §4.2). Not API.
 * Immutable.
 *
 * <p>Header names compare ignoring case. {@link #bodyBytes()} are the bytes as received (the
 * script-master zip, §8.1); {@link #bodyText()} is the body decoded as UTF-8 with every invalid
 * byte replaced by U+FFFD (as the Python and JavaScript references read it), decoded on first use
 * only, so a large binary body is never turned into text unless asked for. {@link #toString()}
 * shows no header value and no body (§13).
 */
public final class RawResponse {

  private final int status;
  private final Map<String, List<String>> headers;
  private final byte[] bodyBytes;

  /** The decoded body; set on first use (a racy single check: decoding twice is harmless). */
  private volatile @Nullable String bodyText;

  /**
   * A response whose bytes are the UTF-8 encoding of {@code bodyText} (in-memory transports).
   *
   * @param status the HTTP status code
   * @param headers the response headers (copied, case-insensitive names)
   * @param bodyText the body
   */
  public RawResponse(int status, Map<String, List<String>> headers, String bodyText) {
    this(status, headers, bodyText.getBytes(StandardCharsets.UTF_8));
    this.bodyText = bodyText;
  }

  private RawResponse(int status, Map<String, List<String>> headers, byte[] bodyBytes) {
    this.status = status;
    this.headers = caseInsensitiveCopy(headers);
    this.bodyBytes = bodyBytes;
  }

  /**
   * A response read from the wire; the text is decoded from the bytes when first asked for.
   *
   * @param status the HTTP status code
   * @param headers the response headers (copied, case-insensitive names)
   * @param body the body bytes (kept, not copied)
   * @return the response
   */
  public static RawResponse of(int status, Map<String, List<String>> headers, byte[] body) {
    return new RawResponse(status, headers, body);
  }

  /**
   * The HTTP status code.
   *
   * @return the status
   */
  public int status() {
    return status;
  }

  /**
   * The response headers.
   *
   * @return an unmodifiable map whose names compare ignoring case
   */
  public Map<String, List<String>> headers() {
    return headers;
  }

  /**
   * The body as text: UTF-8, invalid bytes replaced by U+FFFD.
   *
   * @return the body text
   */
  public String bodyText() {
    String text = bodyText;
    if (text == null) {
      text = new String(bodyBytes, StandardCharsets.UTF_8);
      bodyText = text;
    }
    return text;
  }

  /**
   * The body as received.
   *
   * @return the body bytes (not copied: do not modify)
   */
  public byte[] bodyBytes() {
    return bodyBytes;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof RawResponse r
        && status == r.status
        && headers.equals(r.headers)
        && Arrays.equals(bodyBytes, r.bodyBytes)
        && bodyText().equals(r.bodyText());
  }

  @Override
  public int hashCode() {
    return 31 * (31 * status + headers.hashCode()) + Arrays.hashCode(bodyBytes);
  }

  @Override
  public String toString() {
    return "RawResponse[status="
        + status
        + ", headers="
        + headers.keySet()
        + ", body="
        + bodyBytes.length
        + " bytes]";
  }

  private static Map<String, List<String>> caseInsensitiveCopy(Map<String, List<String>> headers) {
    TreeMap<String, List<String>> copy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
      copy.merge(
          e.getKey(),
          List.copyOf(e.getValue()),
          (a, b) -> {
            List<String> joined = new ArrayList<>(a);
            joined.addAll(b);
            return List.copyOf(joined);
          });
    }
    return Collections.unmodifiableMap(copy);
  }
}
