package in.tradesmartonline.sdk.impl.models;

import in.tradesmartonline.sdk.enums.GttAlertType;
import in.tradesmartonline.sdk.models.OcoLegRow;
import in.tradesmartonline.sdk.models.OcoRow;
import in.tradesmartonline.sdk.models.OcoSide;
import in.tradesmartonline.sdk.models.OcoTrigger;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * The side rule of an OCO row (sdk-behaviour.md §2.9 "Reading back"), behind {@link
 * OcoRow#stopLoss()} and {@link OcoRow#target()}: legs pair with triggers by {@code var_name}
 * ({@code x} first leg, {@code y} second), never by list position; {@code OCO_BUY} takes the higher
 * trigger as the stop-loss, {@code OCO_SELL} the lower; the leg's own {@code trantype} is never
 * consulted. Triggers compare numerically ({@link BigDecimal#compareTo}), so {@code "1400.00"} and
 * {@code "1400"} are equal. A non-OCO row, equal triggers, a missing or repeated {@code var_name},
 * a missing trigger value or a missing leg gives no side.
 */
public final class OcoSides {

  private OcoSides() {}

  /**
   * Whether {@code row}'s alert type is one of the two OCO codes.
   *
   * @param row the row
   * @return whether it is an OCO
   */
  public static boolean isOco(OcoRow row) {
    GttAlertType type = row.alertType();
    return GttAlertType.OCO_BUY.equals(type) || GttAlertType.OCO_SELL.equals(type);
  }

  /**
   * The stop-loss side of {@code row}.
   *
   * @param row the row
   * @return the side, or {@code null} (see the class comment)
   */
  public static @Nullable OcoSide stopLoss(OcoRow row) {
    OcoSide[] sides = sides(row);
    return sides == null ? null : sides[0];
  }

  /**
   * The target side of {@code row}.
   *
   * @param row the row
   * @return the side, or {@code null} (see the class comment)
   */
  public static @Nullable OcoSide target(OcoRow row) {
    OcoSide[] sides = sides(row);
    return sides == null ? null : sides[1];
  }

  /** {@code {stopLoss, target}}, or {@code null} when no side can be decided. */
  private static OcoSide @Nullable [] sides(OcoRow row) {
    if (!isOco(row)) {
      return null;
    }
    BigDecimal x = null;
    BigDecimal y = null;
    int xs = 0;
    int ys = 0;
    for (OcoTrigger trigger : row.ocoTriggers()) {
      if ("x".equals(trigger.varName())) {
        xs++;
        x = trigger.triggerValue();
      } else if ("y".equals(trigger.varName())) {
        ys++;
        y = trigger.triggerValue();
      }
    }
    OcoLegRow first = row.ocoFirst();
    OcoLegRow second = row.ocoSecond();
    if (xs != 1 || ys != 1 || x == null || y == null || first == null || second == null) {
      return null;
    }
    int order = x.compareTo(y);
    if (order == 0) {
      return null;
    }
    OcoSide firstSide = new OcoSide(first, x);
    OcoSide secondSide = new OcoSide(second, y);
    OcoSide higher = order > 0 ? firstSide : secondSide;
    OcoSide lower = order > 0 ? secondSide : firstSide;
    return GttAlertType.OCO_BUY.equals(row.alertType())
        ? new OcoSide[] {higher, lower}
        : new OcoSide[] {lower, higher};
  }
}
