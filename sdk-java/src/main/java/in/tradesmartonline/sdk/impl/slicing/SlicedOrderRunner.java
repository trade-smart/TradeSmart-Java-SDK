package in.tradesmartonline.sdk.impl.slicing;

import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.endpoints.MarketEndpoints;
import in.tradesmartonline.sdk.impl.endpoints.OrderEndpoints;
import in.tradesmartonline.sdk.impl.instruments.ScriptMaster;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.validate.OrderValidation;
import in.tradesmartonline.sdk.models.SecurityInfo;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * {@code placeSlicedOrder} (sdk-behaviour.md §5.7): resolves the contract (the script-master row,
 * then {@code GetSecurityInfo}), plans the slices, refuses what would stop part-way, then places
 * the slices one after another, each an ordinary {@code PlaceOrder} through the call engine (its
 * validation, rate limiter, outcome line; never retried). Not API.
 *
 * <p>Sending stops at the first failure: a definite one ({@link TradeSmartException}) is returned
 * in the result; an unknown outcome is raised as {@link OrderStatusUnknownException} with the
 * partial result; anything else (an interrupt, which the engine raises as {@code
 * CancellationException}, or any other throwable) gets a note listing the order ids placed (a
 * suppressed {@link TradeSmartException}, Java's form of a note), a WARNING summary, and passes
 * through unchanged. The blocking runner serves both clients: the async client runs it on one of
 * its threads, and cancelling the future interrupts that thread.
 */
public final class SlicedOrderRunner {

  private SlicedOrderRunner() {}

  /**
   * Places a sliced order on the calling thread.
   *
   * @param core the client core
   * @param params the order
   * @return the result: complete, or stopped by a definite failure ({@code error})
   * @throws IllegalArgumentException for a refusal of §5.7 before any order (nothing sent)
   * @throws in.tradesmartonline.sdk.errors.ConfigurationException when the client-side order limit
   *     would always stop the slices part-way (nothing sent)
   * @throws in.tradesmartonline.sdk.errors.RateLimitException when the current minute has no room
   *     for every slice (nothing sent)
   * @throws in.tradesmartonline.sdk.errors.RequestValidationException when {@code placeOrder}
   *     refuses the first slice's arguments (nothing sent)
   * @throws OrderStatusUnknownException when a slice's outcome is unknown, with {@link
   *     OrderStatusUnknownException#slicedResult()}
   */
  public static SlicedOrderResult run(ClientCore core, PlaceSlicedOrderParams params) {
    Objects.requireNonNull(params, "params");
    PlaceOrderParams order = params.order();
    SlicePlanner.checkArguments(
        order.quantity(), params.maxSliceQuantity(), params.maxSlices(), order.tradingsymbol());
    long quantity = Objects.requireNonNull(order.quantity());
    String tradingsymbol = Objects.requireNonNull(order.tradingsymbol());
    String exchange = ScriptMaster.exchangeCode(order.exchange());

    Map<String, String> row = core.scriptMaster().index(exchange).instrumentRow(tradingsymbol);
    SlicePlanner.Contract contract = SlicePlanner.contract(row, exchange);
    SecurityInfo info =
        core.engine().call(MarketEndpoints.securityInfo(core, exchange, contract.token()));
    List<Long> slices =
        SlicePlanner.plan(
            quantity,
            contract.lotSize(),
            SlicePlanner.freezeQuantity(info, contract.lotSize()),
            params.maxSliceQuantity(),
            params.maxSlices());
    SlicePlanner.checkDisclosedQuantity(order.disclosedQuantity(), slices);
    SlicePlanner.checkOrderRateFit(slices.size(), core.config());
    SlicePlanner.checkOrderRoom(core.engine().orderRoomWait(slices.size()), core.config());
    // placeOrder's own checks, once, on the first slice's arguments: nothing is sent when they
    // fail.
    OrderValidation.placeOrder(
        core.clientId(), params.withQuantity(slices.get(0)), core.config().algoId());

    Progress progress = new Progress(quantity, slices, core.engine().ordersLog());
    for (long size : slices) {
      String id;
      try {
        id = core.engine().call(OrderEndpoints.placeOrder(core, params.withQuantity(size)));
      } catch (OrderStatusUnknownException e) {
        throw progress.unknown(e);
      } catch (TradeSmartException e) {
        return progress.stopped(e);
      } catch (RuntimeException | Error interruption) {
        progress.interrupted(interruption);
        throw interruption;
      }
      progress.orderIds.add(id);
    }
    return progress.done();
  }

  /** The slices of one call and the ids acknowledged so far. */
  private static final class Progress {
    private final long requested;
    private final List<Long> slices;
    private final SdkLog log;
    final List<String> orderIds = new ArrayList<>();

    Progress(long requested, List<Long> slices, SdkLog log) {
      this.requested = requested;
      this.slices = slices;
      this.log = log;
    }

    SlicedOrderResult result(@Nullable TradeSmartException error) {
      long placed = 0;
      for (int i = 0; i < orderIds.size(); i++) {
        placed += slices.get(i);
      }
      return new SlicedOrderResult(
          requested,
          slices,
          orderIds,
          placed,
          requested - placed,
          orderIds.size() == slices.size(),
          error);
    }

    /** Every slice placed: the complete result, logged at INFO. */
    SlicedOrderResult done() {
      return logged("complete", result(null), false);
    }

    /** A definite failure on the next slice: the partial result with {@code error}, logged. */
    SlicedOrderResult stopped(TradeSmartException error) {
      return logged("stopped (" + error.getClass().getSimpleName() + ")", result(error), false);
    }

    /**
     * An ambiguous slice: the same exception with the partial result attached and a note added to
     * its message; logged at WARNING.
     */
    OrderStatusUnknownException unknown(OrderStatusUnknownException error) {
      SlicedOrderResult partial = result(null);
      String prefix = error.endpoint() + ": order status unknown: ";
      String message = String.valueOf(error.getMessage());
      if (message.startsWith(prefix)) {
        message = message.substring(prefix.length());
      }
      OrderStatusUnknownException noted =
          new OrderStatusUnknownException(
              error.endpoint(),
              message
                  + "; placeSlicedOrder: slice "
                  + (orderIds.size() + 1)
                  + " of "
                  + slices.size()
                  + " has an unknown outcome; "
                  + orderIds.size()
                  + " slice(s) placed ("
                  + partial.placedQuantity()
                  + " of "
                  + requested
                  + "), nothing more was sent. Check orders() before sending anything again.",
              error.httpStatus(),
              error.body(),
              partial);
      noted.setStackTrace(error.getStackTrace());
      logged("unknown", partial, true);
      return noted;
    }

    /**
     * Anything else stopped the loop: a note with the order ids placed so far and the unsent
     * quantity (as a suppressed exception), and a WARNING summary. Never fails; the caller rethrows
     * {@code interruption} unchanged.
     */
    void interrupted(Throwable interruption) {
      SlicedOrderResult partial = result(null);
      String name = interruption.getClass().getSimpleName();
      int count = orderIds.size();
      String pending =
          count < slices.size()
              ? "slice " + (count + 1) + " of " + slices.size() + " may have been sent; "
              : "";
      String note =
          "placeSlicedOrder interrupted ("
              + name
              + "): "
              + count
              + " slice(s) placed (order ids: "
              + (orderIds.isEmpty() ? "none" : String.join(", ", orderIds))
              + "), quantity "
              + partial.placedQuantity()
              + " of "
              + requested
              + " placed, "
              + partial.unsentQuantity()
              + " unsent; "
              + pending
              + "nothing more was sent. Check orders() before sending anything again.";
      try {
        interruption.addSuppressed(new TradeSmartException(note));
      } catch (RuntimeException ignored) {
        // A throwable that refuses suppressed exceptions: the summary line still has the counts.
      }
      logged("interrupted (" + name + ")", partial, true);
    }

    private SlicedOrderResult logged(String word, SlicedOrderResult result, boolean warn) {
      String format = "place_sliced_order {}: {}/{} slices placed, quantity {} placed, {} unsent";
      Object[] args = {
        word,
        result.orderIds().size(),
        result.sliceQuantities().size(),
        result.placedQuantity(),
        result.unsentQuantity()
      };
      if (result.complete() && !warn) {
        log.info(format, args);
      } else {
        log.warn(format, args);
      }
      return result;
    }
  }
}
