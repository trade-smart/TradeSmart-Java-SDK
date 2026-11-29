package in.tradesmartonline.sdk.impl.options;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;

/**
 * One option contract of the script master, as {@link OptionContracts#findOption} reads it
 * (sdk-behaviour.md §10.4). Internal: not the public wire model {@code models.OptionContract}. Not
 * API.
 *
 * @param exchange the {@code Exchange}, trimmed and upper-cased
 * @param tradingsymbol the {@code TradingSymbol}, trimmed
 * @param token the {@code Token}, trimmed
 * @param symbol the {@code Symbol} (the underlying family), trimmed
 * @param expiry the expiry date
 * @param optionType {@code CE} or {@code PE}
 * @param strike the strike as written in the file (trailing zeros kept)
 * @param tickSize the {@code TickSize}, or {@code null} when blank or not a decimal
 * @param lotSize the {@code LotSize} (a fraction truncated), or {@code null} when blank or missing
 */
public record OptionContract(
    String exchange,
    String tradingsymbol,
    String token,
    String symbol,
    LocalDate expiry,
    String optionType,
    BigDecimal strike,
    @Nullable BigDecimal tickSize,
    @Nullable Integer lotSize) {}
