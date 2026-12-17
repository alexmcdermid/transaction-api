package com.transactionapi.dto;

import com.transactionapi.constants.Currency;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Summary of the filtered closed trades. {@code positions} rounds them up per symbol, instrument,
 * direction and currency. {@code taxYear} echoes the filter and is null for all years.
 * {@code marginInterestAccrued} instead covers every filtered margin trade held during that year, whenever
 * it closed, counting only the days inside the year; for all years it is each trade's whole holding.
 */
public record TaxReportSummaryResponse(
        Integer taxYear,
        int tradeCount,
        LocalDate firstClosedOn,
        LocalDate lastClosedOn,
        int repurchaseFlagCount,
        List<SummaryRow> totals,
        List<SummaryRow> years,
        List<SummaryRow> months,
        List<SummaryRow> accounts,
        List<SummaryRow> symbols,
        List<PositionSummaryRow> positions,
        List<SummaryRow> assetTypes,
        List<SummaryRow> taxTreatment,
        List<MarginInterestAccrued> marginInterestAccrued
) {

    /** Estimated margin interest accrued in the period, per recorded currency, by {@code tradeCount} trades. */
    public record MarginInterestAccrued(Currency currency, int tradeCount, BigDecimal marginInterest) {
    }
}
