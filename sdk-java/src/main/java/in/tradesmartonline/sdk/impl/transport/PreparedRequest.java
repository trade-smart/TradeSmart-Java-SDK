package in.tradesmartonline.sdk.impl.transport;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A request ready to send, fully built before it is handed over (sdk-behaviour.md §5.2). Not API.
 *
 * <p>A non-null {@code body} is sent as a {@code POST} of exactly these bytes (every REST call,
 * §3.1); a {@code null} body is a {@code GET} (the script-master download, §8.1). The transport
 * sets the {@code User-Agent} itself, so one in {@code headers} is ignored. {@link #toString()}
 * shows no header value and no body: they hold the access token and the payload (§13).
 *
 * @param uri the absolute {@code http(s)} URL
 * @param headers header names and values (copied; insertion order kept)
 * @param body the body bytes of a POST, or {@code null} for a GET
 */
@SuppressWarnings("ArrayRecordComponent") // equals and hashCode below compare the bytes
public record PreparedRequest(URI uri, Map<String, String> headers, byte @Nullable [] body) {

  /** Copies the headers. */
  public PreparedRequest {
    headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
  }

  /**
   * The HTTP method.
   *
   * @return {@code POST} with a body, {@code GET} without
   */
  public String method() {
    return body == null ? "GET" : "POST";
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof PreparedRequest r
        && uri.equals(r.uri)
        && headers.equals(r.headers)
        && Arrays.equals(body, r.body);
  }

  @Override
  public int hashCode() {
    return 31 * (31 * uri.hashCode() + headers.hashCode()) + Arrays.hashCode(body);
  }

  @Override
  public String toString() {
    return "PreparedRequest["
        + method()
        + " "
        + uri.getRawPath()
        + ", headers="
        + headers.keySet()
        + ", body="
        + (body == null ? 0 : body.length)
        + " bytes]";
  }
}
