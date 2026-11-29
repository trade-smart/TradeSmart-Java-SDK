package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.models.Holding;
import in.tradesmartonline.sdk.models.Limits;
import in.tradesmartonline.sdk.models.Position;
import in.tradesmartonline.sdk.params.Expect;
import in.tradesmartonline.sdk.params.HoldingsParams;
import java.util.List;

/**
 * {@code Limits}, {@code PositionBook} and {@code Holdings} (sdk-behaviour.md §2.3; Python {@code
 * endpoints/portfolio.py}). Not API.
 */
public final class PortfolioEndpoints {

  private static final String LIMITS = "Limits";
  private static final String POSITION_BOOK = "PositionBook";
  private static final String HOLDINGS = "Holdings";

  private PortfolioEndpoints() {}

  /**
   * {@code margins()}: {@code uid}, {@code actid}.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<Limits> margins(ClientCore core) {
    String uid = core.clientId();
    return Reads.read(
        LIMITS,
        Reads.payload("uid", uid, "actid", uid),
        Expect.OBJECT,
        false,
        Reads.object(core, LIMITS, Specs.LIMITS));
  }

  /**
   * {@code positions()}: {@code uid}, {@code actid}.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<List<Position>> positions(ClientCore core) {
    String uid = core.clientId();
    return Reads.read(
        POSITION_BOOK,
        Reads.payload("uid", uid, "actid", uid),
        Expect.LIST,
        true,
        Reads.list(core, POSITION_BOOK, Specs.POSITION));
  }

  /**
   * {@code holdings(params)}: {@code uid}, {@code actid}, {@code prd} (default {@code C}).
   *
   * @param core the client core
   * @param params the product
   * @return the call
   * @throws RequestValidationException on field {@code prd} for a product that is not one of {@link
   *     Product}'s members
   */
  public static CallSpec<List<Holding>> holdings(ClientCore core, HoldingsParams params) {
    Product product = params.product();
    if (!product.isKnown()) {
      throw RequestValidationException.of("prd", "enum", "unknown product");
    }
    String uid = core.clientId();
    return Reads.read(
        HOLDINGS,
        Reads.payload("uid", uid, "actid", uid, "prd", product.wire()),
        Expect.LIST,
        true,
        Reads.list(core, HOLDINGS, Specs.HOLDING));
  }
}
