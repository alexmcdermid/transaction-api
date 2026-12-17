package com.transactionapi.dto;

import com.transactionapi.constants.Currency;
import com.transactionapi.constants.TaxReportInstrument;
import com.transactionapi.constants.TradeDirection;
import java.math.BigDecimal;

/**
 * Round-up of the closed trades of one symbol, instrument, direction and currency, such as AAPL short
 * calls in USD. Buy and sell follow the direction: a long buys at entry and sells at exit, a short sells
 * at entry and buys back at exit, so {@code totalSold} of short options is the premium collected.
 * <ul>
 *   <li>{@code quantity}: shares, or option contracts.</li>
 *   <li>{@code averageBuyPrice} / {@code averageSellPrice}: quantity-weighted, per share (the quoted
 *       option price for options), 4 decimals.</li>
 *   <li>{@code totalBought} / {@code totalSold}: price * quantity * multiplier.</li>
 *   <li>{@code averageNetPnlPerUnit}: per share, or per option contract.</li>
 *   <li>{@code averageDaysHeld}: open to close, 1 decimal.</li>
 * </ul>
 */
public record PositionSummaryRow(
        String symbol,
        TaxReportInstrument instrument,
        TradeDirection direction,
        Currency currency,
        int tradeCount,
        int winningTrades,
        int losingTrades,
        BigDecimal quantity,
        BigDecimal averageBuyPrice,
        BigDecimal averageSellPrice,
        BigDecimal totalBought,
        BigDecimal totalSold,
        BigDecimal fees,
        BigDecimal marginInterest,
        BigDecimal netRealizedPnl,
        BigDecimal averageNetPnlPerTrade,
        BigDecimal averageNetPnlPerUnit,
        BigDecimal averageDaysHeld
) {
}
