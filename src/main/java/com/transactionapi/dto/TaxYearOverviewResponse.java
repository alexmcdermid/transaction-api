package com.transactionapi.dto;

import java.util.List;

/**
 * The caller's tax years, newest first: every year with a closed trade, plus the current year.
 * {@code symbols} lists that year's closed-trade symbols alphabetically, for the report symbol picker.
 */
public record TaxYearOverviewResponse(int currentTaxYear, List<TaxYear> years) {

    public record TaxYear(int taxYear, long closedTradeCount, List<String> symbols) {
    }
}
