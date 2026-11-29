package in.tradesmartonline.sdk.models;

import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.impl.models.OcoSides;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A GTT list row that may be an OCO (sdk-behaviour.md §2.9 "Reading back"): {@link Gtt} of {@code
 * pendingGtts()} and {@link TriggeredGtt} of {@code triggeredGtts()}. The readers {@link #isOco()},
 * {@link #stopLoss()} and {@link #target()} are chosen by the row's {@link #alertType()} and the
 * trigger values, never by the slot or the leg's own transaction type: for {@link
 * GttAlertType#OCO_BUY} the leg with the higher trigger is the stop-loss, for {@link
 * GttAlertType#OCO_SELL} the lower. Legs pair with triggers by {@code var_name} ({@code x} the
 * first leg, {@code y} the second).
 *
 * @since 2.1.0
 */
public sealed interface OcoRow permits Gtt, TriggeredGtt {

  /**
   * The row's alert type ({@code ai_t}).
   *
   * @return the alert type, or {@code null} when absent
   */
  @Nullable GttAlertType alertType();

  /**
   * The first leg ({@code place_order_params}).
   *
   * @return the leg, or {@code null} on a plain GTT row or when the leg fails to parse
   */
  @Nullable OcoLegRow ocoFirst();

  /**
   * The second leg ({@code place_order_params_leg2}).
   *
   * @return the leg, or {@code null} on a plain GTT row or when the leg fails to parse
   */
  @Nullable OcoLegRow ocoSecond();

  /**
   * The trigger values ({@code oivariable}).
   *
   * @return the triggers; empty on a plain GTT row and when the list fails to parse (never {@code
   *     null})
   */
  List<OcoTrigger> ocoTriggers();

  /**
   * Whether the row is an OCO.
   *
   * @return {@code true} when {@link #alertType()} is {@link GttAlertType#OCO_BUY} or {@link
   *     GttAlertType#OCO_SELL}
   */
  default boolean isOco() {
    return OcoSides.isOco(this);
  }

  /**
   * The stop-loss side.
   *
   * @return the leg and its trigger value, or {@code null} on a plain GTT row, when the two
   *     triggers are numerically equal, or when a leg or trigger is missing or its {@code var_name}
   *     repeats
   */
  default @Nullable OcoSide stopLoss() {
    return OcoSides.stopLoss(this);
  }

  /**
   * The target side.
   *
   * @return the leg and its trigger value, or {@code null} in the cases {@link #stopLoss()} is
   */
  default @Nullable OcoSide target() {
    return OcoSides.target(this);
  }
}
