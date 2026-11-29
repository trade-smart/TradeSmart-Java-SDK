package in.tradesmartonline.sdk.testing;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One REST call the offline broker received: the endpoint and its decoded {@code jData} payload,
 * with secrets masked (sdk-behaviour.md §13).
 *
 * @param endpoint the endpoint name, such as {@code PlaceOrder}
 * @param payload the payload in wire order (values are text, or nested maps and lists),
 *     unmodifiable
 * @since 2.1.0
 */
public record OfflineRequest(String endpoint, Map<String, @Nullable Object> payload) {

  /** Checks the parts and keeps an unmodifiable copy of the payload. */
  public OfflineRequest {
    Objects.requireNonNull(endpoint, "endpoint");
    payload = Collections.unmodifiableMap(new LinkedHashMap<>(payload));
  }
}
