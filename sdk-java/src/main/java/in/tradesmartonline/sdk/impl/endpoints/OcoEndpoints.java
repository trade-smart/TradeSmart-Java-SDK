package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.validate.OcoValidation;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The OCO writes {@code PlaceOCOOrder}, {@code ModifyOCOOrder} and {@code CancelOCOOrder}
 * (sdk-behaviour.md §2.9, §4.2.1, §5.6; Python {@code endpoints/oco.py}). State-changing like the
 * GTT writes, through the same call spec: never retried, an ambiguous outcome is {@code
 * OrderStatusUnknownException} pointing to {@code pending_gtts()}, success only on the observed
 * word with a non-blank {@code al_id} (checked by the classifier). The result is the alert id. Not
 * API.
 */
public final class OcoEndpoints {

  private static final String PLACE = "PlaceOCOOrder";
  private static final String MODIFY = "ModifyOCOOrder";
  private static final String CANCEL = "CancelOCOOrder";
  private static final String AL_ID = "al_id";

  private OcoEndpoints() {}

  /**
   * {@code placeOco(params)}: returns the ack's {@code al_id}.
   *
   * @param core the client core
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> placeOco(ClientCore core, PlaceOcoParams params) {
    Objects.requireNonNull(params, "params");
    return GttEndpoints.write(core, PLACE, OcoValidation.placeOco(core.clientId(), params), null);
  }

  /**
   * {@code modifyOco(alertId, params)}: the whole OCO again; returns the ack's {@code al_id} as the
   * server sent it, with one DEBUG line on {@code tradesmart} when it differs from {@code alertId}.
   *
   * @param core the client core
   * @param alertId the alert id (non-blank)
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   */
  public static CallSpec<String> modifyOco(
      ClientCore core, @Nullable String alertId, ModifyOcoParams params) {
    Objects.requireNonNull(params, "params");
    Map<String, Object> payload = OcoValidation.modifyOco(core.clientId(), alertId, params);
    return GttEndpoints.write(core, MODIFY, payload, (String) payload.get(AL_ID));
  }

  /**
   * {@code cancelOco(alertId)}: returns the ack's {@code al_id} as the server sent it, with one
   * DEBUG line on {@code tradesmart} when it differs from {@code alertId}.
   *
   * @param core the client core
   * @param alertId the alert id (non-blank)
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException on {@code al_id}
   */
  public static CallSpec<String> cancelOco(ClientCore core, @Nullable String alertId) {
    Map<String, String> payload = OcoValidation.cancelOco(core.clientId(), alertId);
    return GttEndpoints.write(core, CANCEL, payload, payload.get(AL_ID));
  }
}
