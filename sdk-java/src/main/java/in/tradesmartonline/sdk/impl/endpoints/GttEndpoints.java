package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.models.ModelParseException;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.validate.OrderValidation;
import in.tradesmartonline.sdk.models.Gtt;
import in.tradesmartonline.sdk.models.TriggeredGtt;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.ModifyGttParams;
import in.tradesmartonline.sdk.params.PlaceGttParams;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The GTT reads {@code GetPendingGTTOrder}, {@code GetTrgOi} and {@code GetEnabledGTTs}, and the
 * GTT writes {@code PlaceGTTOrder}, {@code ModifyGTTOrder} and {@code CancelGTTOrder}
 * (sdk-behaviour.md §2.3, §2.8, §4.2.1, §4.3; Python {@code endpoints/gtt.py}). The writes are
 * state-changing: never retried, an ambiguous outcome is {@code OrderStatusUnknownException}. Not
 * API.
 */
public final class GttEndpoints {

  private static final String PENDING = "GetPendingGTTOrder";
  private static final String TRIGGERED = "GetTrgOi";
  private static final String ENABLED = "GetEnabledGTTs";
  private static final String PLACE = "PlaceGTTOrder";
  private static final String MODIFY = "ModifyGTTOrder";
  private static final String CANCEL = "CancelGTTOrder";
  private static final String AL_ID = "al_id";

  private GttEndpoints() {}

  /**
   * {@code pendingGtts()}: {@code uid} only, as documented.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<Gtt>> pendingGtts(ClientCore core) {
    return Reads.read(
        PENDING,
        Reads.payload("uid", core.clientId()),
        Expect.LIST,
        true,
        Reads.list(core, PENDING, Specs.GTT));
  }

  /**
   * {@code triggeredGtts()}: {@code uid}, {@code actid}, as documented.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<TriggeredGtt>> triggeredGtts(ClientCore core) {
    String uid = core.clientId();
    return Reads.read(
        TRIGGERED,
        Reads.payload("uid", uid, "actid", uid),
        Expect.LIST,
        true,
        Reads.list(core, TRIGGERED, Specs.TRIGGERED_GTT));
  }

  /**
   * {@code gttAlertTypes()}: {@code uid} only; the {@code ai_ts[].ai_t} values in the server's
   * order.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<String>> gttAlertTypes(ClientCore core) {
    return Reads.read(
        ENABLED,
        Reads.payload("uid", core.clientId()),
        Expect.OBJECT,
        true,
        GttEndpoints::alertTypes);
  }

  /**
   * The alert families: "no data" and {@code []} are none, and so is an {@code Ok} object without
   * {@code ai_ts} (or with {@code null}); anything else that is not a list of objects with a text
   * {@code ai_t} is a {@code ResponseParseException}. {@code request_time} is not parsed.
   */
  private static List<String> alertTypes(Classifier.Classified result) {
    Object body = Reads.body(result);
    if (result instanceof Classifier.Empty || (body instanceof List<?> l && l.isEmpty())) {
      return List.of();
    }
    if (!(body instanceof Map<?, ?> map)) {
      throw badAlertTypes(body);
    }
    Object items = map.get("ai_ts");
    if (items == null) {
      return List.of();
    }
    if (!(items instanceof List<?> list)) {
      throw badAlertTypes(body);
    }
    List<String> families = new ArrayList<>(list.size());
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> entry) || !(entry.get("ai_t") instanceof String family)) {
        throw badAlertTypes(body);
      }
      families.add(family);
    }
    return Collections.unmodifiableList(families);
  }

  private static ResponseParseException badAlertTypes(@Nullable Object body) {
    return Reads.parseError(ENABLED, "ai_ts must be a list of objects with a text ai_t", body);
  }

  // ------------------------------------------------------------------ writes (§2.8, §4.2.1)

  /**
   * {@code placeGtt(params)}: returns the ack's {@code al_id}.
   *
   * @param core the client core
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   *     (an OCO alert type included)
   */
  public static CallSpec<String> placeGtt(ClientCore core, PlaceGttParams params) {
    Objects.requireNonNull(params, "params");
    return write(core, PLACE, OrderValidation.placeGtt(core.clientId(), params), null);
  }

  /**
   * {@code modifyGtt(alertId, params)}: returns the ack's {@code al_id} as the server sent it; one
   * DEBUG line on {@code tradesmart} when it differs from {@code alertId}.
   *
   * @param core the client core
   * @param alertId the alert id (non-blank)
   * @param params the parameters
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when a parameter is invalid
   *     (an OCO alert type included)
   */
  public static CallSpec<String> modifyGtt(
      ClientCore core, @Nullable String alertId, ModifyGttParams params) {
    Objects.requireNonNull(params, "params");
    Map<String, String> payload = OrderValidation.modifyGtt(core.clientId(), alertId, params);
    return write(core, MODIFY, payload, payload.get(AL_ID));
  }

  /**
   * {@code cancelGtt(alertId)}: returns the ack's {@code al_id} as the server sent it; one DEBUG
   * line on {@code tradesmart} when it differs from {@code alertId}.
   *
   * @param core the client core
   * @param alertId the alert id (non-blank)
   * @return the call
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException on {@code al_id}
   */
  public static CallSpec<String> cancelGtt(ClientCore core, @Nullable String alertId) {
    Map<String, String> payload = OrderValidation.cancelGtt(core.clientId(), alertId);
    return write(core, CANCEL, payload, payload.get(AL_ID));
  }

  /**
   * A GTT or OCO write: state-changing (never retried); the classifier already required the success
   * word, a non-blank {@code al_id} and no {@code emsg}. The result and the outcome id is that
   * {@code al_id}, exactly as received.
   *
   * @param sent the alert id sent (modify, cancel), or {@code null} (place)
   */
  static CallSpec<String> write(
      ClientCore core, String endpoint, Map<String, ?> payload, @Nullable String sent) {
    return CallSpec.<String>builder(
            endpoint,
            payload,
            result -> {
              String returned = alertId(endpoint, Reads.body(result));
              if (sent != null && !returned.equals(sent)) {
                core.rootLog()
                    .debug("{}: the acknowledged alert id differs from the one sent", endpoint);
              }
              return returned;
            })
        .stateChanging(true)
        .ackId(id -> id)
        .build();
  }

  /** The {@code al_id} of an accepted acknowledgement; an unusable one is an unknown outcome. */
  private static String alertId(String endpoint, @Nullable Object body) {
    if (body instanceof Map<?, ?> map
        && map.get(AL_ID) instanceof String id
        && !Whitespace.isBlank(id)) {
      return id;
    }
    throw new OrderStatusUnknownException(
        endpoint,
        endpoint
            + " was accepted by the server but the acknowledgement carried no alert id; check"
            + " pending_gtts() before acting",
        null,
        ModelParseException.redactedBody(body));
  }
}
