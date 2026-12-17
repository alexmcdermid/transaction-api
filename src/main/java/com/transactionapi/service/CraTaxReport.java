package com.transactionapi.service;

import com.transactionapi.constants.Currency;
import com.transactionapi.model.Trade;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.NavigableMap;
import java.util.UUID;

/**
 * The CRA view of the caller's taxable trades in Canadian dollars, next to the tracker's lot view. Amounts are
 * converted at the Bank of Canada USD/CAD rate of each transaction's date; margin interest, which accrues over
 * the year, at the year's average. {@code taxYear} null means all years.
 */
record CraTaxReport(
        Integer taxYear,
        List<YearTotal> yearTotals,
        List<Disposition> dispositions,
        List<CostLedgerRow> costLedger,
        List<SuperficialLoss> superficialLosses,
        List<OptionPremium> optionPremiums,
        List<MarginInterestYear> marginInterest,
        List<LotTrade> lotView,
        NavigableMap<LocalDate, BigDecimal> ratesUsed,
        LocalDate ratesAsOf
) {

    /**
     * Whether any USD amount is dated after {@code ratesAsOf}, the day the report ran, and so converted at the
     * latest published rate instead of its own day's.
     */
    boolean usesProvisionalRates() {
        return (!ratesUsed.isEmpty() && ratesUsed.lastKey().isAfter(ratesAsOf))
                || marginInterest.stream()
                        .anyMatch(year -> year.currency() != Currency.CAD && year.year() > ratesAsOf.getYear());
    }

    enum DispositionKind {
        SHARES,
        SHORT_SALE,
        OPTION
    }

    /**
     * One taxable disposition. {@code allowableGainLossCad} is the gain or loss less any superficial loss
     * denied, which is what Schedule 3 totals.
     */
    record Disposition(
            LocalDate date,
            UUID tradeId,
            String symbol,
            String description,
            DispositionKind kind,
            String accountName,
            BigDecimal proceedsCad,
            BigDecimal costCad,
            BigDecimal outlaysCad,
            BigDecimal gainLossCad,
            BigDecimal superficialLossDeniedCad
    ) {
        BigDecimal allowableGainLossCad() {
            return gainLossCad.add(superficialLossDeniedCad);
        }
    }

    enum LedgerEntry {
        OPENING_BALANCE,
        BUY,
        SELL,
        SUPERFICIAL_LOSS_ADDED
    }

    /** One row of the pooled cost ledger: the transaction, then the pool's balances after it. */
    record CostLedgerRow(
            String symbol,
            LocalDate date,
            LedgerEntry entry,
            UUID tradeId,
            String accountName,
            BigDecimal quantity,
            BigDecimal price,
            Currency currency,
            BigDecimal cadPerUnit,
            BigDecimal amountCad,
            BigDecimal sharesHeld,
            BigDecimal totalCostCad,
            BigDecimal averageCostCad,
            BigDecimal gainLossCad
    ) {
    }

    /** A losing share sale checked against purchases from 30 days before to 30 days after it. */
    record SuperficialLoss(
            LocalDate saleDate,
            UUID tradeId,
            String symbol,
            BigDecimal sharesSold,
            BigDecimal lossCad,
            BigDecimal sharesBoughtInWindow,
            BigDecimal sharesHeldAfterWindow,
            BigDecimal deniedCad,
            String addedTo
    ) {
    }

    enum PremiumOutcome {
        BOUGHT_BACK,
        EXPIRED,
        ASSIGNED
    }

    /**
     * A written option, recognized net at close as the tracker records it. {@code writtenInEarlierYear} marks
     * options written in an earlier year than they closed: under s.49(1) of the Income Tax Act the premium
     * belongs to the year written, so an accountant may move it.
     */
    record OptionPremium(
            UUID tradeId,
            String symbol,
            String description,
            LocalDate writtenOn,
            LocalDate closedOn,
            PremiumOutcome outcome,
            BigDecimal premiumCad,
            BigDecimal closingCostCad,
            BigDecimal feesCad,
            BigDecimal netCad,
            boolean writtenInEarlierYear,
            String note
    ) {
    }

    /** Estimated margin interest accrued in a year by taxable trades in one currency. */
    record MarginInterestYear(
            int year,
            Currency currency,
            int tradeCount,
            BigDecimal interest,
            BigDecimal cadPerUnit,
            BigDecimal interestCad
    ) {
    }

    /** A recorded round trip, its own lot, in CAD, as the tracker sees it. */
    record LotTrade(
            Trade trade,
            String accountName,
            boolean taxFree,
            BigDecimal proceedsCad,
            BigDecimal costCad,
            BigDecimal outlaysCad,
            BigDecimal gainLossCad
    ) {
    }

    /**
     * One tax year in CAD. {@code netCapitalGainCad} is the Schedule 3 total; {@code lotViewNetCad} is the
     * tracker's per-trade total for the same trades, for comparison. Margin interest is listed on its own
     * and is not netted into gains.
     */
    record YearTotal(
            int year,
            BigDecimal proceedsCad,
            BigDecimal costCad,
            BigDecimal outlaysCad,
            BigDecimal gainsCad,
            BigDecimal lossesCad,
            BigDecimal superficialLossDeniedCad,
            BigDecimal netCapitalGainCad,
            BigDecimal optionPremiumNetCad,
            BigDecimal marginInterestCad,
            BigDecimal lotViewNetCad
    ) {
    }
}
