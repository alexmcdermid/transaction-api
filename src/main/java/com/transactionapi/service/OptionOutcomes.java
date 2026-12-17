package com.transactionapi.service;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Trade;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * How each option round trip ended. Trades record no close reason, so an option closed at a price of
 * zero is read as expired unless a same-account share trade settles it at the strike on that day:
 * <ul>
 *   <li>a written call is assigned when shares are sold at the strike on the option's close date;</li>
 *   <li>a written put is assigned when shares are bought at the strike on the option's close date.</li>
 * </ul>
 * Anything else is a normal close. Bought options are never read as exercised.
 */
final class OptionOutcomes {

    enum Kind {
        CLOSED,
        EXPIRED,
        ASSIGNED
    }

    /** {@code shareTrade} is the share trade an assignment settled into; null otherwise. */
    record Outcome(Kind kind, Trade shareTrade) {
    }

    private static final Outcome CLOSED = new Outcome(Kind.CLOSED, null);
    private static final Outcome EXPIRED = new Outcome(Kind.EXPIRED, null);

    private final Map<UUID, Outcome> outcomeByOptionTradeId;

    private OptionOutcomes(Map<UUID, Outcome> outcomeByOptionTradeId) {
        this.outcomeByOptionTradeId = outcomeByOptionTradeId;
    }

    /** {@code trades} must include the share trades of the options' symbols, from every account. */
    static OptionOutcomes infer(List<Trade> trades) {
        List<Trade> longShareTrades = trades.stream()
                .filter(trade -> trade.getAssetType() == AssetType.STOCK && trade.getDirection() == TradeDirection.LONG)
                .sorted(Comparator.comparing(trade -> trade.getId().toString()))
                .toList();
        Map<UUID, Outcome> outcomes = new HashMap<>();
        for (Trade trade : trades) {
            if (trade.getAssetType() == AssetType.OPTION) {
                outcomes.put(trade.getId(), outcomeOf(trade, longShareTrades));
            }
        }
        return new OptionOutcomes(outcomes);
    }

    Outcome of(Trade optionTrade) {
        return outcomeByOptionTradeId.getOrDefault(optionTrade.getId(), CLOSED);
    }

    private static Outcome outcomeOf(Trade option, List<Trade> longShareTrades) {
        if (option.getExitPrice().signum() != 0) {
            return CLOSED;
        }
        if (option.getDirection() == TradeDirection.SHORT && option.getStrikePrice() != null) {
            Optional<Trade> settlement = longShareTrades.stream()
                    .filter(shares -> shares.getSymbol().equals(option.getSymbol()))
                    .filter(shares -> Objects.equals(shares.getAccountId(), option.getAccountId()))
                    .filter(shares -> option.getOptionType() == OptionType.CALL
                            ? option.getClosedAt().equals(shares.getClosedAt())
                                    && shares.getExitPrice().compareTo(option.getStrikePrice()) == 0
                            : option.getClosedAt().equals(shares.getOpenedAt())
                                    && shares.getEntryPrice().compareTo(option.getStrikePrice()) == 0)
                    .findFirst();
            if (settlement.isPresent()) {
                return new Outcome(Kind.ASSIGNED, settlement.get());
            }
        }
        return EXPIRED;
    }
}
