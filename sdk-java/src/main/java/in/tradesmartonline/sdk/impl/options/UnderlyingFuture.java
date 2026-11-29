package in.tradesmartonline.sdk.impl.options;

import java.time.LocalDate;

/**
 * The future chosen as an option's underlying (sdk-behaviour.md §10.4). Not API.
 *
 * @param tradingsymbol the future's {@code TradingSymbol}, trimmed
 * @param token the future's {@code Token}, trimmed
 * @param expiry the future's expiry date
 * @param sameExpiry whether it expires on the option's expiry date
 */
public record UnderlyingFuture(
    String tradingsymbol, String token, LocalDate expiry, boolean sameExpiry) {}
