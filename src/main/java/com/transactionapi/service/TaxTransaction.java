package com.transactionapi.service;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.TaxTransactionAction;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Trade;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * One side of a recorded round trip. Each trade gives an opening row ({@code <trade id>-open}) and a closing
 * row ({@code <trade id>-close}). The trade records one fee for the round trip, so it sits on the closing row.
 * {@code relatedTradeId} links an assigned option to the share trade it settled into.
 */
record TaxTransaction(
        String transactionId,
        Trade trade,
        TaxTransactionAction action,
        LocalDate date,
        BigDecimal price,
        BigDecimal fees,
        UUID relatedTradeId
) {

    private static final Comparator<TaxTransaction> CHRONOLOGICAL = Comparator
            .comparing(TaxTransaction::date)
            .thenComparing(transaction -> transaction.isOpening() ? 0 : 1)
            .thenComparing(transaction -> transaction.trade().getId().toString());

    boolean isOpening() {
        return transactionId.endsWith("-open");
    }

    /** {@code price * quantity * multiplier}, unrounded. */
    BigDecimal grossAmount() {
        return price.multiply(trade.getQuantity()).multiply(TradeCalculations.multiplier(trade.getAssetType()));
    }

    /** Both rows of every trade, by date, opening rows before closing rows on a day, then by trade id. */
    static List<TaxTransaction> of(List<Trade> trades, OptionOutcomes outcomes) {
        List<TaxTransaction> transactions = new ArrayList<>();
        for (Trade trade : trades) {
            String id = trade.getId().toString();
            transactions.add(new TaxTransaction(
                    id + "-open", trade, openingAction(trade), trade.getOpenedAt(), trade.getEntryPrice(), BigDecimal.ZERO, null));
            OptionOutcomes.Outcome outcome = trade.getAssetType() == AssetType.OPTION
                    ? outcomes.of(trade)
                    : new OptionOutcomes.Outcome(OptionOutcomes.Kind.CLOSED, null);
            transactions.add(new TaxTransaction(
                    id + "-close",
                    trade,
                    closingAction(trade, outcome.kind()),
                    trade.getClosedAt(),
                    trade.getExitPrice(),
                    trade.getFees(),
                    outcome.shareTrade() != null ? outcome.shareTrade().getId() : null
            ));
        }
        transactions.sort(CHRONOLOGICAL);
        return transactions;
    }

    private static TaxTransactionAction openingAction(Trade trade) {
        boolean isShort = trade.getDirection() == TradeDirection.SHORT;
        if (trade.getAssetType() == AssetType.STOCK) {
            return isShort ? TaxTransactionAction.SELL_SHORT : TaxTransactionAction.BUY;
        }
        return isShort ? TaxTransactionAction.SELL_TO_OPEN : TaxTransactionAction.BUY_TO_OPEN;
    }

    private static TaxTransactionAction closingAction(Trade trade, OptionOutcomes.Kind outcome) {
        boolean isShort = trade.getDirection() == TradeDirection.SHORT;
        if (trade.getAssetType() == AssetType.STOCK) {
            return isShort ? TaxTransactionAction.BUY_TO_COVER : TaxTransactionAction.SELL;
        }
        return switch (outcome) {
            case EXPIRED -> TaxTransactionAction.EXPIRED;
            case ASSIGNED -> TaxTransactionAction.ASSIGNED;
            case CLOSED -> isShort ? TaxTransactionAction.BUY_TO_CLOSE : TaxTransactionAction.SELL_TO_CLOSE;
        };
    }
}
