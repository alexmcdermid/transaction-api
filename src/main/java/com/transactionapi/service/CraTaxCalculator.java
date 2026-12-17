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
import java.util.LinkedHashMap;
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
    /** Every USD/CAD rate a conversion actually used, by the transaction date it converted. */
    private final NavigableMap<LocalDate, BigDecimal> ratesUsed = new TreeMap<>();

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

        // Only what the period needs is converted, so an unrelated old trade without a rate can't break it.
        for (Trade option : taxable) {
            if (option.getAssetType() == AssetType.OPTION && neededForPeriod(option)) {
                addOption(option);
            }
        }
        Map<String, List<Trade>> longSharesBySymbol = trades.stream()
                .filter(trade -> trade.getAssetType() == AssetType.STOCK && trade.getDirection() == TradeDirection.LONG)
                .collect(Collectors.groupingBy(Trade::getSymbol, TreeMap::new, Collectors.toList()));
        longSharesBySymbol.forEach(this::poolShares);
        for (Trade trade : taxable) {
            if (trade.getAssetType() == AssetType.STOCK && trade.getDirection() == TradeDirection.SHORT
                    && inPeriod(trade.getClosedAt())) {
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
                ratesUsed,
                rates.today()
        );
    }

    /**
     * An option closed in the period, or a written put assigned before the period ends: the shares it put
     * into the pool carry its premium into the period's cost.
     */
    private boolean neededForPeriod(Trade option) {
        if (inPeriod(option.getClosedAt())) {
            return true;
        }
        boolean assignedPut = option.getDirection() == TradeDirection.SHORT
                && option.getOptionType() == OptionType.PUT
                && outcomes.of(option).kind() == OptionOutcomes.Kind.ASSIGNED;
        return assignedPut && !option.getClosedAt().isAfter(periodEnd());
    }

    private LocalDate periodEnd() {
        return taxYear != null ? LocalDate.of(taxYear, 12, 31) : LocalDate.MAX;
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
            if (!inPeriod(option.getClosedAt())) {
                return;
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

    /**
     * Runs one symbol's taxable long share trades through an average-cost pool, up to the end of the period.
     * Amounts are converted as each event is reached, so events after the period need no rate.
     */
    private void poolShares(String symbol, List<Trade> longShareTradesInEveryAccount) {
        List<PoolEvent> events = new ArrayList<>();
        for (Trade trade : longShareTradesInEveryAccount) {
            if (!accounts.isTaxFree(trade.getAccountId())) {
                events.add(new PoolEvent(trade, true, trade.getOpenedAt()));
                events.add(new PoolEvent(trade, false, trade.getClosedAt()));
            }
        }
        events.sort(Comparator.comparing(PoolEvent::date)
                .thenComparing(event -> event.buy() ? 0 : 1)
                .thenComparing(event -> event.trade().getId().toString()));

        LocalDate periodStart = taxYear != null ? LocalDate.of(taxYear, 1, 1) : LocalDate.MIN;
        BigDecimal shares = BigDecimal.ZERO;
        BigDecimal totalCost = ZERO;
        // Denied losses waiting for the substitute purchase they belong to, by that purchase's trade id.
        Map<UUID, BigDecimal> pendingDenialByTradeId = new HashMap<>();
        boolean openingWritten = taxYear == null;

        for (PoolEvent event : events) {
            if (event.date().isAfter(periodEnd())) {
                break;
            }
            if (!openingWritten && !event.date().isBefore(periodStart)) {
                openingWritten = true;
                addOpeningBalance(symbol, periodStart, shares, totalCost);
            }
            Trade trade = event.trade();
            BigDecimal quantity = trade.getQuantity();
            if (event.buy()) {
                BigDecimal buyCostCad = cad(trade.getEntryPrice().multiply(quantity), trade.getCurrency(), trade.getOpenedAt())
                        .add(assignedCostAdjustmentCad.getOrDefault(trade.getId(), ZERO));
                shares = shares.add(quantity);
                totalCost = totalCost.add(buyCostCad);
                ledger(symbol, event, LedgerEntry.BUY, trade.getEntryPrice(), buyCostCad, shares, totalCost, null);
                BigDecimal pendingDenial = pendingDenialByTradeId.remove(trade.getId());
                if (pendingDenial != null) {
                    totalCost = totalCost.add(pendingDenial);
                    ledger(symbol, event, LedgerEntry.SUPERFICIAL_LOSS_ADDED, null, pendingDenial, shares, totalCost, null);
                }
                continue;
            }

            BigDecimal proceedsCad = cad(trade.getExitPrice().multiply(quantity), trade.getCurrency(), trade.getClosedAt())
                    .add(assignedPremiumProceedsCad.getOrDefault(trade.getId(), ZERO));
            BigDecimal outlaysCad = cad(trade.getFees(), trade.getCurrency(), trade.getClosedAt())
                    .add(assignedFeesOutlaysCad.getOrDefault(trade.getId(), ZERO));
            BigDecimal costSold = shares.signum() == 0
                    ? ZERO
                    : totalCost.multiply(quantity).divide(shares, 2, RoundingMode.HALF_UP);
            BigDecimal gain = proceedsCad.subtract(costSold).subtract(outlaysCad);
            shares = shares.subtract(quantity);
            totalCost = shares.signum() == 0 ? ZERO : totalCost.subtract(costSold);
            ledger(symbol, event, LedgerEntry.SELL, trade.getExitPrice(), proceedsCad, shares, totalCost, gain);

            BigDecimal denied = ZERO;
            if (gain.signum() < 0) {
                SuperficialLossCheck check = checkSuperficialLoss(trade, gain.negate(), longShareTradesInEveryAccount);
                denied = check.deniedCad();
                List<String> destinations = new ArrayList<>();
                if (check.addNowCad().signum() > 0) {
                    totalCost = totalCost.add(check.addNowCad());
                    ledger(symbol, event, LedgerEntry.SUPERFICIAL_LOSS_ADDED, null, check.addNowCad(), shares, totalCost, null);
                    destinations.add("Added " + check.addNowCad() + " to the cost of the " + symbol + " shares held "
                            + event.date());
                }
                for (Map.Entry<Trade, BigDecimal> later : check.addAtPurchaseCad().entrySet()) {
                    pendingDenialByTradeId.merge(later.getKey().getId(), later.getValue(), BigDecimal::add);
                    destinations.add("Added " + later.getValue() + " to the cost of the " + symbol + " shares bought "
                            + later.getKey().getOpenedAt());
                }
                if (check.lostCad().signum() > 0) {
                    destinations.add(destinations.isEmpty()
                            ? "Lost: the substitute shares are in a tax-free account"
                            : check.lostCad() + " lost to tax-free account repurchases");
                }
                superficialLosses.add(new SuperficialLoss(
                        event.date(), trade.getId(), symbol, quantity, gain.negate(), check.sharesBought(),
                        check.sharesHeld(), denied,
                        denied.signum() > 0 ? String.join("; ", destinations) : "Not superficial"
                ));
            }
            dispositions.add(new Disposition(
                    event.date(), trade.getId(), symbol, TradeLots.description(trade), DispositionKind.SHARES,
                    accounts.name(trade.getAccountId()), proceedsCad, costSold, outlaysCad, gain, denied
            ));
        }
        if (!openingWritten && shares.signum() > 0) {
            addOpeningBalance(symbol, periodStart, shares, totalCost);
        }
    }

    /**
     * Denied = loss * min(sold, bought, held) / sold, counting shares bought from 30 days before to 30 days
     * after the sale and held at the end of day 30, in any account. The denial follows the substitute
     * shares: those bought in the window, other than the sold trade, and still held after it. A substitute
     * in a tax-free account takes its share with it (lost); a taxable one bought by the sale date is already
     * in the pool; a taxable one bought later receives its share when bought. When the only substitutes are
     * shares held from before the window (the sold lot itself was bought in it), the pool still holding them
     * receives the taxable share.
     */
    private SuperficialLossCheck checkSuperficialLoss(Trade sale, BigDecimal lossCad, List<Trade> longShareTradesInEveryAccount) {
        LocalDate saleDate = sale.getClosedAt();
        LocalDate windowStart = saleDate.minusDays(SUPERFICIAL_LOSS_WINDOW_DAYS);
        LocalDate windowEnd = saleDate.plusDays(SUPERFICIAL_LOSS_WINDOW_DAYS);
        BigDecimal bought = BigDecimal.ZERO;
        BigDecimal heldTaxable = BigDecimal.ZERO;
        BigDecimal held = BigDecimal.ZERO;
        List<Trade> substitutes = new ArrayList<>();
        for (Trade trade : longShareTradesInEveryAccount) {
            boolean boughtInWindow = !trade.getOpenedAt().isBefore(windowStart) && !trade.getOpenedAt().isAfter(windowEnd);
            boolean heldAfterWindow = !trade.getOpenedAt().isAfter(windowEnd) && trade.getClosedAt().isAfter(windowEnd);
            if (boughtInWindow) {
                bought = bought.add(trade.getQuantity());
            }
            if (heldAfterWindow) {
                held = held.add(trade.getQuantity());
                if (!accounts.isTaxFree(trade.getAccountId())) {
                    heldTaxable = heldTaxable.add(trade.getQuantity());
                }
                if (boughtInWindow && !trade.getId().equals(sale.getId())) {
                    substitutes.add(trade);
                }
            }
        }
        BigDecimal sold = sale.getQuantity();
        BigDecimal substituted = sold.min(bought).min(held);
        if (substituted.signum() <= 0) {
            return new SuperficialLossCheck(bought, held, ZERO, ZERO, Map.of(), ZERO);
        }
        BigDecimal denied = lossCad.multiply(substituted).divide(sold, 2, RoundingMode.HALF_UP).min(lossCad);

        if (substitutes.isEmpty()) {
            BigDecimal taxableShare = denied.multiply(heldTaxable).divide(held, 2, RoundingMode.HALF_UP);
            return new SuperficialLossCheck(bought, held, denied, taxableShare, Map.of(), denied.subtract(taxableShare));
        }
        substitutes.sort(Comparator.comparing(Trade::getOpenedAt).thenComparing(trade -> trade.getId().toString()));
        BigDecimal substituteShares = substitutes.stream().map(Trade::getQuantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal addNow = ZERO;
        BigDecimal lost = ZERO;
        Map<Trade, BigDecimal> addAtPurchase = new LinkedHashMap<>();
        BigDecimal allocated = ZERO;
        for (int index = 0; index < substitutes.size(); index++) {
            Trade substitute = substitutes.get(index);
            // The last substitute takes the rounding remainder, so the parts always add up to the denial.
            BigDecimal part = index == substitutes.size() - 1
                    ? denied.subtract(allocated)
                    : denied.multiply(substitute.getQuantity()).divide(substituteShares, 2, RoundingMode.HALF_UP);
            allocated = allocated.add(part);
            if (accounts.isTaxFree(substitute.getAccountId())) {
                lost = lost.add(part);
            } else if (!substitute.getOpenedAt().isAfter(saleDate)) {
                addNow = addNow.add(part);
            } else {
                addAtPurchase.merge(substitute, part, BigDecimal::add);
            }
        }
        return new SuperficialLossCheck(bought, held, denied, addNow, addAtPurchase, lost);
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
        BigDecimal units = trade.getQuantity().multiply(TradeCalculations.multiplier(trade.getAssetType()));
        boolean isShort = trade.getDirection() == TradeDirection.SHORT;
        // Proceeds arrive when the position is sold, cost when it is bought; a short sells first. Exact
        // values are converted before rounding, as the CRA view does, so a single lot matches it.
        BigDecimal proceedsCad = isShort
                ? cad(trade.getEntryPrice().multiply(units), trade.getCurrency(), trade.getOpenedAt())
                : cad(trade.getExitPrice().multiply(units), trade.getCurrency(), trade.getClosedAt());
        BigDecimal costCad = isShort
                ? cad(trade.getExitPrice().multiply(units), trade.getCurrency(), trade.getClosedAt())
                : cad(trade.getEntryPrice().multiply(units), trade.getCurrency(), trade.getOpenedAt());
        BigDecimal outlaysCad = cad(trade.getFees(), trade.getCurrency(), trade.getClosedAt());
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

    private boolean inPeriod(LocalDate date) {
        return taxYear == null || date.getYear() == taxYear;
    }

    private BigDecimal cad(BigDecimal amount, Currency currency, LocalDate date) {
        BigDecimal rate = rates.cadPer(currency, date);
        if (currency != Currency.CAD) {
            ratesUsed.put(date, rate);
        }
        return amount.multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageCost(BigDecimal totalCost, BigDecimal shares) {
        return shares.signum() == 0 ? null : totalCost.divide(shares, 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal sum(List<BigDecimal> amounts) {
        return amounts.stream().reduce(ZERO, BigDecimal::add);
    }

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    /** A taxable long share trade's buy or sell. */
    private record PoolEvent(Trade trade, boolean buy, LocalDate date) {
    }

    /**
     * The denial and where it goes: {@code addNowCad} to the pool at the sale, {@code addAtPurchaseCad} to
     * the pool when each later substitute is bought, {@code lostCad} to tax-free accounts.
     */
    private record SuperficialLossCheck(
            BigDecimal sharesBought,
            BigDecimal sharesHeld,
            BigDecimal deniedCad,
            BigDecimal addNowCad,
            Map<Trade, BigDecimal> addAtPurchaseCad,
            BigDecimal lostCad
    ) {
    }
}
