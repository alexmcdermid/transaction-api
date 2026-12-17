package com.transactionapi.service;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Trade;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** A recorded round trip as its own lot, the tracker's view: proceeds, cost and fees in the trade's currency. */
final class TradeLots {

    private TradeLots() {
    }

    /**
     * LONG sells at exit and bought at entry; SHORT sold at entry and bought back at exit. Outlays are the
     * recorded fees, and {@code gainLoss = proceeds - cost - outlays}, so every lot foots exactly. Estimated
     * margin interest is a cost of borrowing, not of the sale, so it stays out: gain/loss exceeds recorded
     * realized P/L by that interest.
     */
    static Lot lot(Trade trade) {
        BigDecimal units = trade.getQuantity().multiply(TradeCalculations.multiplier(trade.getAssetType()));
        BigDecimal entryValue = trade.getEntryPrice().multiply(units).setScale(2, RoundingMode.HALF_UP);
        BigDecimal exitValue = trade.getExitPrice().multiply(units).setScale(2, RoundingMode.HALF_UP);
        boolean isShort = trade.getDirection() == TradeDirection.SHORT;
        BigDecimal proceeds = isShort ? entryValue : exitValue;
        BigDecimal cost = isShort ? exitValue : entryValue;
        BigDecimal outlays = trade.getFees().setScale(2, RoundingMode.HALF_UP);
        return new Lot(proceeds, cost, outlays, proceeds.subtract(cost).subtract(outlays));
    }

    /** {@code 100 AAPL} for stock, {@code 2 AAPL 2025-03-21 150 CALL} for options. */
    static String description(Trade trade) {
        String quantityAndSymbol = plain(trade.getQuantity()) + " " + trade.getSymbol();
        if (trade.getAssetType() != AssetType.OPTION) {
            return quantityAndSymbol;
        }
        return quantityAndSymbol + " " + trade.getExpiryDate() + " " + plain(trade.getStrikePrice())
                + " " + trade.getOptionType().name();
    }

    private static String plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return (stripped.scale() < 0 ? stripped.setScale(0) : stripped).toPlainString();
    }

    record Lot(BigDecimal proceeds, BigDecimal cost, BigDecimal outlays, BigDecimal gainLoss) {
    }
}
