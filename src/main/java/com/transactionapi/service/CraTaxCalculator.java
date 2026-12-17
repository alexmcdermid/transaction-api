package com.transactionapi.service;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Trade;
import com.transactionapi.service.CraTaxReport.CostLedgerRow;
import com.transactionapi.service.CraTaxReport.Disposition;
import com.transactionapi.service.CraTaxReport.DispositionKind;
import com.transactionapi.service.CraTaxReport.LedgerEntry;
import com.transactionapi.service.CraTaxReport.LotTrade;
import com.transactionapi.service.CraTaxReport.MarginInterestYear;
import com.transactionapi.service.CraTaxReport.OptionPremium;
import com.transactionapi.service.CraTaxReport.PremiumOutcome;
import com.transactionapi.service.CraTaxReport.SuperficialLoss;
import com.transactionapi.service.CraTaxReport.YearTotal;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Builds the CRA view from recorded round trips. Rules, all in CAD at each transaction date's rate:
 * <ul>
 *   <li><b>Shares (long):</b> pooled per symbol across every taxable account (unassigned counts as taxable),
 *       at average cost. A sale's gain is proceeds - average cost of the shares sold - fees.</li>
 *   <li><b>Superficial loss:</b> a losing share sale is denied {@code loss * min(sold, bought, held) / sold},
 *       counting shares bought from 30 days before to 30 days after the sale and held at the end of day 30, in
 *       any account. The part matching shares held in taxable accounts is added to the pool's cost; the part
 *       matching tax-free accounts is lost.</li>
 *   <li><b>Short sales</b> are each their own disposition when covered: proceeds at the short sale's date,
 *       cost at the cover's date. Not checked for superficial losses.</li>
 *   <li><b>Options</b> are each their own disposition when closed. A written option is recognized net at
 *       close (premium - cost to close), as the tracker records it. An assigned written call adds its premium
 *       to the proceeds of the share sale it settled into; an assigned written put takes its premium off the
 *       cost of the shares bought. Its fees follow the premium.</li>
 *   <li><b>Margin interest</b> is the tracker's estimate per year, converted at the year's average rate, and
 *       kept separate from gains.</li>
 * </ul>
 * Fees are recorded once per round trip and are applied at the close.
 */
final class CraTaxCalculator {

    private static final int SUPERFICIAL_LOSS_WINDOW_DAYS = 30;

    private final Integer taxYear;
    private final ReportAccounts accounts;
    private final OptionOutcomes outcomes;
    private final UsdCadRates.RateTable rates;

    private final List<Disposition> dispositions = new ArrayList<>();
    private final List<CostLedgerRow> costLedger = new ArrayList<>();
    private final List<SuperficialLoss> superficialLosses = new ArrayList<>();
    private final List<OptionPremium> optionPremiums = new ArrayList<>();
    private final Map<UUID, BigDecimal> assignedPremiumProceedsCad = new HashMap<>();
    private final Map<UUID, BigDecimal> assignedFeesOutlaysCad = new HashMap<>();
    private final Map<UUID, BigDecimal> assignedCostAdjustmentCad = new HashMap<>();

    private CraTaxCalculator(Integer taxYear, ReportAccounts accounts, OptionOutcomes outcomes, UsdCadRates.RateTable rates) {
        this.taxYear = taxYear;
        this.accounts = accounts;
        this.outcomes = outcomes;
        this.rates = rates;
    }

    /**
     * {@code trades} must hold every recorded trade of the symbols in scope, from every account and year:
     * pooled cost needs the full history, and superficial losses look at tax-free accounts and the next year.
     */
    static CraTaxReport compute(
            Integer taxYear,
            List<Trade> trades,
            ReportAccounts accounts,
            OptionOutcomes outcomes,
            UsdCadRates.RateTable rates
    ) {
        return new CraTaxCalculator(taxYear, accounts, outcomes, rates).compute(trades);
    }

    private CraTaxReport compute(List<Trade> trades) {
        List<Trade> taxable = trades.stream().filter(trade -> !accounts.isTaxFree(trade.getAccountId())).toList();

        for (Trade option : taxable) {
            if (option.getAssetType() == AssetType.OPTION) {
                addOption(option);
            }
        }
        Map<String, List<Trade>> longSharesBySymbol = trades.stream()
                .filter(trade -> trade.getAssetType() == AssetType.STOCK && trade.getDirection() == TradeDirection.LONG)
                .collect(Collectors.groupingBy(Trade::getSymbol, TreeMap::new, Collectors.toList()));
        longSharesBySymbol.forEach(this::poolShares);
        for (Trade trade : taxable) {
            if (trade.getAssetType() == AssetType.STOCK && trade.getDirection() == TradeDirection.SHORT) {
                addShortSale(trade);
            }
        }

        List<Disposition> periodDispositions = dispositions.stream()
                .filter(disposition -> inPeriod(disposition.date()))
                .sorted(Comparator.comparing(Disposition::date)
                        .thenComparing(Disposition::symbol)
                        .thenComparing(disposition -> disposition.tradeId().toString()))
                .toList();
        List<OptionPremium> periodPremiums = optionPremiums.stream()
                .filter(premium -> inPeriod(premium.closedOn()))
                .sorted(Comparator.comparing(OptionPremium::closedOn).thenComparing(premium -> premium.tradeId().toString()))
                .toList();
        List<LotTrade> lotView = trades.stream()
                .filter(trade -> inPeriod(trade.getClosedAt()))
                .sorted(Comparator.comparing(Trade::getClosedAt).thenComparing(trade -> trade.getId().toString()))
                .map(this::lotTrade)
                .toList();
        List<MarginInterestYear> marginInterest = marginInterest(taxable);

        return new CraTaxReport(
                taxYear,
                yearTotals(periodDispositions, periodPremiums, marginInterest, lotView),
                periodDispositions,
                costLedger,
                superficialLosses.stream().filter(loss -> inPeriod(loss.saleDate())).toList(),
                periodPremiums,
                marginInterest,
                lotView,
                ratesUsed(taxable)
        );
    }

    private void addOption(Trade option) {
        BigDecimal units = option.getQuantity().multiply(TradeCalculations.multiplier(option.getAssetType()));
        BigDecimal openValueCad = cad(option.getEntryPrice().multiply(units), option.getCurrency(), option.getOpenedAt());
        BigDecimal closeValueCad = cad(option.getExitPrice().multiply(units), option.getCurrency(), option.getClosedAt());
        BigDecimal feesCad = cad(option.getFees(), option.getCurrency(), option.getClosedAt());
        OptionOutcomes.Outcome outcome = outcomes.of(option);
        String description = TradeLots.description(option);
        boolean written = option.getDirection() == TradeDirection.SHORT;

        if (written && outcome.kind() == OptionOutcomes.Kind.ASSIGNED) {
            Trade shares = outcome.shareTrade();
            boolean call = option.getOptionType() == OptionType.CALL;
            if (call) {
                assignedPremiumProceedsCad.merge(shares.getId(), openValueCad, BigDecimal::add);
                assignedFeesOutlaysCad.merge(shares.getId(), feesCad, BigDecimal::add);
            } else {
                assignedCostAdjustmentCad.merge(shares.getId(), feesCad.subtract(openValueCad), BigDecimal::add);
            }
            optionPremiums.add(new OptionPremium(
                    option.getId(), option.getSymbol(), description, option.getOpenedAt(), option.getClosedAt(),
                    PremiumOutcome.ASSIGNED, openValueCad, ZERO, feesCad, ZERO,
                    option.getOpenedAt().getYear() < option.getClosedAt().getYear(),
                    call
                            ? "Premium added to the proceeds of the " + option.getSymbol() + " shares sold " + shares.getClosedAt()
                            : "Premium taken off the cost of the " + option.getSymbol() + " shares bought " + shares.getOpenedAt()
            ));
            return;
        }

        BigDecimal proceedsCad = written ? openValueCad : closeValueCad;
        BigDecimal costCad = written ? closeValueCad : openValueCad;
        boolean expired = outcome.kind() == OptionOutcomes.Kind.EXPIRED;
        dispositions.add(new Disposition(
                option.getClosedAt(), option.getId(), option.getSymbol(), description + (expired ? " expired" : ""),
                DispositionKind.OPTION, accounts.name(option.getAccountId()), proceedsCad, costCad, feesCad,
                proceedsCad.subtract(costCad).subtract(feesCad), ZERO
        ));
        if (written) {
            optionPremiums.add(new OptionPremium(
                    option.getId(), option.getSymbol(), description, option.getOpenedAt(), option.getClosedAt(),
                    expired ? PremiumOutcome.EXPIRED : PremiumOutcome.BOUGHT_BACK, openValueCad, closeValueCad, feesCad,
                    openValueCad.subtract(closeValueCad).subtract(feesCad),
                    option.getOpenedAt().getYear() < option.getClosedAt().getYear(),
                    ""
            ));
        }
    }

    private void addShortSale(Trade trade) {
        BigDecimal proceedsCad = cad(trade.getEntryPrice().multiply(trade.getQuantity()), trade.getCurrency(), trade.getOpenedAt());
        BigDecimal costCad = cad(trade.getExitPrice().multiply(trade.getQuantity()), trade.getCurrency(), trade.getClosedAt());
        BigDecimal feesCad = cad(trade.getFees(), trade.getCurrency(), trade.getClosedAt());
        dispositions.add(new Disposition(
                trade.getClosedAt(), trade.getId(), trade.getSymbol(), TradeLots.description(trade) + " short",
                DispositionKind.SHORT_SALE, accounts.name(trade.getAccountId()), proceedsCad, costCad, feesCad,
                proceedsCad.subtract(costCad).subtract(feesCad), ZERO
        ));
    }

    /** Runs one symbol's taxable long share trades through an average-cost pool. */
    private void poolShares(String symbol, List<Trade> longShareTradesInEveryAccount) {
        List<PoolEvent> events = new ArrayList<>();
        for (Trade trade : longShareTradesInEveryAccount) {
            if (accounts.isTaxFree(trade.getAccountId())) {
                continue;
            }
            BigDecimal buyCostCad = cad(trade.getEntryPrice().multiply(trade.getQuantity()), trade.getCurrency(), trade.getOpenedAt())
                    .add(assignedCostAdjustmentCad.getOrDefault(trade.getId(), ZERO));
            BigDecimal proceedsCad = cad(trade.getExitPrice().multiply(trade.getQuantity()), trade.getCurrency(), trade.getClosedAt())
                    .add(assignedPremiumProceedsCad.getOrDefault(trade.getId(), ZERO));
            BigDecimal outlaysCad = cad(trade.getFees(), trade.getCurrency(), trade.getClosedAt())
                    .add(assignedFeesOutlaysCad.getOrDefault(trade.getId(), ZERO));
            events.add(new PoolEvent(trade, true, trade.getOpenedAt(), buyCostCad, ZERO));
            events.add(new PoolEvent(trade, false, trade.getClosedAt(), proceedsCad, outlaysCad));
        }
        events.sort(Comparator.comparing(PoolEvent::date)
                .thenComparing(event -> event.buy() ? 0 : 1)
                .thenComparing(event -> event.trade().getId().toString()));

        LocalDate periodStart = taxYear != null ? LocalDate.of(taxYear, 1, 1) : LocalDate.MIN;
        BigDecimal shares = BigDecimal.ZERO;
        BigDecimal totalCost = ZERO;
        // Denied losses from sales that emptied the pool wait for the repurchase they belong to.
        List<PendingDenial> pendingDenials = new ArrayList<>();
        boolean openingWritten = taxYear == null;

        for (int index = 0; index < events.size(); index++) {
            PoolEvent event = events.get(index);
            if (taxYear != null && event.date().getYear() > taxYear) {
                break;
            }
            if (!openingWritten && !event.date().isBefore(periodStart)) {
                openingWritten = true;
                addOpeningBalance(symbol, periodStart, shares, totalCost);
            }
            Trade trade = event.trade();
            BigDecimal quantity = trade.getQuantity();
            if (event.buy()) {
                shares = shares.add(quantity);
                totalCost = totalCost.add(event.amountCad());
                ledger(symbol, event, LedgerEntry.BUY, trade.getEntryPrice(), event.amountCad(), shares, totalCost, null);
                for (PendingDenial pending : pendingDenials) {
                    if (!event.date().isAfter(pending.until())) {
                        totalCost = totalCost.add(pending.amountCad());
                        ledger(symbol, event, LedgerEntry.SUPERFICIAL_LOSS_ADDED, null, pending.amountCad(), shares, totalCost, null);
                    }
                }
                pendingDenials.clear();
                continue;
            }

            BigDecimal costSold = shares.signum() == 0
                    ? ZERO
                    : totalCost.multiply(quantity).divide(shares, 2, RoundingMode.HALF_UP);
            BigDecimal gain = event.amountCad().subtract(costSold).subtract(event.outlaysCad());
            shares = shares.subtract(quantity);
            totalCost = shares.signum() == 0 ? ZERO : totalCost.subtract(costSold);
            ledger(symbol, event, LedgerEntry.SELL, trade.getExitPrice(), event.amountCad(), shares, totalCost, gain);

            BigDecimal denied = ZERO;
            if (gain.signum() < 0) {
                SuperficialLossCheck check = checkSuperficialLoss(trade, gain.negate(), longShareTradesInEveryAccount);
                denied = check.deniedCad();
                if (denied.signum() > 0) {
                    BigDecimal addedToPool = check.taxableShareOfDenied();
                    String addedTo;
                    if (addedToPool.signum() == 0) {
                        addedTo = "Lost: the substitute shares are in a tax-free account";
                    } else if (shares.signum() > 0) {
                        totalCost = totalCost.add(addedToPool);
                        ledger(symbol, event, LedgerEntry.SUPERFICIAL_LOSS_ADDED, null, addedToPool, shares, totalCost, null);
                        addedTo = "Added " + addedToPool + " to the cost of the " + symbol + " shares held " + event.date();
                    } else {
                        LocalDate until = event.date().plusDays(SUPERFICIAL_LOSS_WINDOW_DAYS);
                        pendingDenials.add(new PendingDenial(addedToPool, until));
                        LocalDate repurchase = nextTaxableBuy(events, index, until);
                        addedTo = "Added " + addedToPool + " to the cost of the " + symbol + " shares bought "
                                + (repurchase != null ? repurchase : "after the sale");
                    }
                    BigDecimal lost = denied.subtract(addedToPool);
                    if (lost.signum() > 0 && addedToPool.signum() > 0) {
                        addedTo += "; " + lost + " lost to tax-free account repurchases";
                    }
                    superficialLosses.add(new SuperficialLoss(
                            event.date(), trade.getId(), symbol, quantity, gain.negate(), check.sharesBought(),
                            check.sharesHeld(), denied, addedTo
                    ));
                } else {
                    superficialLosses.add(new SuperficialLoss(
                            event.date(), trade.getId(), symbol, quantity, gain.negate(), check.sharesBought(),
                            check.sharesHeld(), ZERO, "Not superficial"
                    ));
                }
            }
            dispositions.add(new Disposition(
                    event.date(), trade.getId(), symbol, TradeLots.description(trade), DispositionKind.SHARES,
                    accounts.name(trade.getAccountId()), event.amountCad(), costSold, event.outlaysCad(), gain, denied
            ));
        }
        if (!openingWritten && shares.signum() > 0) {
            addOpeningBalance(symbol, periodStart, shares, totalCost);
        }
    }

    private SuperficialLossCheck checkSuperficialLoss(Trade sale, BigDecimal lossCad, List<Trade> longShareTradesInEveryAccount) {
        LocalDate windowStart = sale.getClosedAt().minusDays(SUPERFICIAL_LOSS_WINDOW_DAYS);
        LocalDate windowEnd = sale.getClosedAt().plusDays(SUPERFICIAL_LOSS_WINDOW_DAYS);
        BigDecimal bought = BigDecimal.ZERO;
        BigDecimal heldTaxable = BigDecimal.ZERO;
        BigDecimal heldTaxFree = BigDecimal.ZERO;
        for (Trade trade : longShareTradesInEveryAccount) {
            if (!trade.getOpenedAt().isBefore(windowStart) && !trade.getOpenedAt().isAfter(windowEnd)) {
                bought = bought.add(trade.getQuantity());
            }
            boolean heldAfterWindow = !trade.getOpenedAt().isAfter(windowEnd) && trade.getClosedAt().isAfter(windowEnd);
            if (heldAfterWindow) {
                if (accounts.isTaxFree(trade.getAccountId())) {
                    heldTaxFree = heldTaxFree.add(trade.getQuantity());
                } else {
                    heldTaxable = heldTaxable.add(trade.getQuantity());
                }
            }
        }
        BigDecimal held = heldTaxable.add(heldTaxFree);
        BigDecimal sold = sale.getQuantity();
        BigDecimal substituted = sold.min(bought).min(held);
        if (substituted.signum() <= 0) {
            return new SuperficialLossCheck(bought, held, ZERO, ZERO);
        }
        BigDecimal denied = lossCad.multiply(substituted).divide(sold, 2, RoundingMode.HALF_UP).min(lossCad);
        BigDecimal taxableShare = denied.multiply(heldTaxable).divide(held, 2, RoundingMode.HALF_UP);
        return new SuperficialLossCheck(bought, held, denied, taxableShare);
    }

    private static LocalDate nextTaxableBuy(List<PoolEvent> events, int fromIndex, LocalDate until) {
        for (int index = fromIndex + 1; index < events.size(); index++) {
            PoolEvent event = events.get(index);
            if (event.date().isAfter(until)) {
                return null;
            }
            if (event.buy()) {
                return event.date();
            }
        }
        return null;
    }

    private void addOpeningBalance(String symbol, LocalDate periodStart, BigDecimal shares, BigDecimal totalCost) {
        if (shares.signum() <= 0) {
            return;
        }
        costLedger.add(new CostLedgerRow(
                symbol, periodStart, LedgerEntry.OPENING_BALANCE, null, "", null, null, null, null, null,
                shares, totalCost, averageCost(totalCost, shares), null
        ));
    }

    private void ledger(
            String symbol,
            PoolEvent event,
            LedgerEntry entry,
            BigDecimal price,
            BigDecimal amountCad,
            BigDecimal shares,
            BigDecimal totalCost,
            BigDecimal gainLossCad
    ) {
        if (!inPeriod(event.date())) {
            return;
        }
        Trade trade = event.trade();
        boolean transaction = entry == LedgerEntry.BUY || entry == LedgerEntry.SELL;
        costLedger.add(new CostLedgerRow(
                symbol, event.date(), entry, trade.getId(), accounts.name(trade.getAccountId()),
                transaction ? trade.getQuantity() : null, price, transaction ? trade.getCurrency() : null,
                transaction ? rates.cadPer(trade.getCurrency(), event.date()) : null, amountCad,
                shares, totalCost, averageCost(totalCost, shares), gainLossCad
        ));
    }

    private LotTrade lotTrade(Trade trade) {
        TradeLots.Lot lot = TradeLots.lot(trade);
        boolean isShort = trade.getDirection() == TradeDirection.SHORT;
        // Proceeds arrive when the position is sold; cost when it is bought. A short sells first.
        BigDecimal proceedsCad = cad(lot.proceeds(), trade.getCurrency(), isShort ? trade.getOpenedAt() : trade.getClosedAt());
        BigDecimal costCad = cad(lot.cost(), trade.getCurrency(), isShort ? trade.getClosedAt() : trade.getOpenedAt());
        BigDecimal outlaysCad = cad(lot.outlays(), trade.getCurrency(), trade.getClosedAt());
        return new LotTrade(
                trade, accounts.name(trade.getAccountId()), accounts.isTaxFree(trade.getAccountId()),
                proceedsCad, costCad, outlaysCad, proceedsCad.subtract(costCad).subtract(outlaysCad)
        );
    }

    private List<MarginInterestYear> marginInterest(List<Trade> taxable) {
        Map<Integer, Map<Currency, List<BigDecimal>>> accruedByYearAndCurrency = new TreeMap<>();
        for (Trade trade : taxable) {
            if (trade.getMarginRate() == null || trade.getMarginRate().signum() <= 0) {
                continue;
            }
            for (int year = trade.getOpenedAt().getYear(); year <= trade.getClosedAt().getYear(); year++) {
                if (taxYear != null && year != taxYear) {
                    continue;
                }
                BigDecimal accrued = TradeCalculations.marginInterestAccruedBetween(
                        trade, LocalDate.of(year, 1, 1), LocalDate.of(year + 1, 1, 1));
                if (accrued.signum() != 0) {
                    accruedByYearAndCurrency
                            .computeIfAbsent(year, ignored -> new TreeMap<>(Comparator.comparing(Currency::name)))
                            .computeIfAbsent(trade.getCurrency(), ignored -> new ArrayList<>())
                            .add(accrued);
                }
            }
        }
        List<MarginInterestYear> rows = new ArrayList<>();
        accruedByYearAndCurrency.forEach((year, byCurrency) -> byCurrency.forEach((currency, amounts) -> {
            BigDecimal interest = amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
            BigDecimal cadPerUnit = currency == Currency.CAD ? BigDecimal.ONE : rates.annualAverageCadPerUsd(year);
            rows.add(new MarginInterestYear(
                    year, currency, amounts.size(), interest, cadPerUnit,
                    interest.multiply(cadPerUnit).setScale(2, RoundingMode.HALF_UP)
            ));
        }));
        return rows;
    }

    private List<YearTotal> yearTotals(
            List<Disposition> periodDispositions,
            List<OptionPremium> periodPremiums,
            List<MarginInterestYear> marginInterest,
            List<LotTrade> lotView
    ) {
        TreeSet<Integer> years = new TreeSet<>();
        periodDispositions.forEach(disposition -> years.add(disposition.date().getYear()));
        marginInterest.forEach(row -> years.add(row.year()));
        lotView.forEach(lot -> years.add(lot.trade().getClosedAt().getYear()));
        if (taxYear != null) {
            years.add(taxYear);
        }
        List<YearTotal> totals = new ArrayList<>();
        for (int year : years) {
            List<Disposition> yearDispositions = periodDispositions.stream()
                    .filter(disposition -> disposition.date().getYear() == year)
                    .toList();
            totals.add(new YearTotal(
                    year,
                    sum(yearDispositions.stream().map(Disposition::proceedsCad).toList()),
                    sum(yearDispositions.stream().map(Disposition::costCad).toList()),
                    sum(yearDispositions.stream().map(Disposition::outlaysCad).toList()),
                    sum(yearDispositions.stream().map(Disposition::allowableGainLossCad).filter(gain -> gain.signum() > 0).toList()),
                    sum(yearDispositions.stream().map(Disposition::allowableGainLossCad).filter(gain -> gain.signum() < 0).toList()),
                    sum(yearDispositions.stream().map(Disposition::superficialLossDeniedCad).toList()),
                    sum(yearDispositions.stream().map(Disposition::allowableGainLossCad).toList()),
                    sum(periodPremiums.stream().filter(premium -> premium.closedOn().getYear() == year).map(OptionPremium::netCad).toList()),
                    sum(marginInterest.stream().filter(row -> row.year() == year).map(MarginInterestYear::interestCad).toList()),
                    sum(lotView.stream()
                            .filter(lot -> !lot.taxFree() && lot.trade().getClosedAt().getYear() == year)
                            .map(LotTrade::gainLossCad)
                            .toList())
            ));
        }
        return totals;
    }

    private NavigableMap<LocalDate, BigDecimal> ratesUsed(List<Trade> taxable) {
        LocalDate first = taxable.stream()
                .filter(trade -> trade.getCurrency() != Currency.CAD)
                .map(Trade::getOpenedAt)
                .min(Comparator.naturalOrder())
                .orElse(null);
        if (first == null) {
            return new TreeMap<>();
        }
        LocalDate last = taxYear != null ? LocalDate.of(taxYear, 12, 31) : taxable.stream()
                .map(Trade::getClosedAt)
                .max(Comparator.naturalOrder())
                .orElse(first);
        if (taxYear != null && first.isBefore(LocalDate.of(taxYear, 1, 1))) {
            first = LocalDate.of(taxYear, 1, 1);
        }
        return rates.between(first, last);
    }

    private boolean inPeriod(LocalDate date) {
        return taxYear == null || date.getYear() == taxYear;
    }

    private BigDecimal cad(BigDecimal amount, Currency currency, LocalDate date) {
        return amount.multiply(rates.cadPer(currency, date)).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageCost(BigDecimal totalCost, BigDecimal shares) {
        return shares.signum() == 0 ? null : totalCost.divide(shares, 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal sum(List<BigDecimal> amounts) {
        return amounts.stream().reduce(ZERO, BigDecimal::add);
    }

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    /** A taxable long share trade's buy (amount is its cost) or sell (amount is its proceeds). */
    private record PoolEvent(Trade trade, boolean buy, LocalDate date, BigDecimal amountCad, BigDecimal outlaysCad) {
    }

    private record SuperficialLossCheck(
            BigDecimal sharesBought,
            BigDecimal sharesHeld,
            BigDecimal deniedCad,
            BigDecimal taxableShareOfDenied
    ) {
    }

    private record PendingDenial(BigDecimal amountCad, LocalDate until) {
    }
}
