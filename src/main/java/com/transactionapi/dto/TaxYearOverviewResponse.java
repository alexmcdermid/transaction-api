package com.transactionapi.dto;

import com.transactionapi.constants.TaxYearPassStatus;
import java.util.List;

/**
 * Free overview of the caller's tax years, newest first: every year with a closed trade, plus the current
 * year. {@code symbols} lists that year's closed-trade symbols alphabetically, for the symbol picker.
 * {@code allYearsUnlocked} is true for admins, who read every year and all-years reports without a pass.
 */
public record TaxYearOverviewResponse(
        int currentTaxYear,
        boolean checkoutEnabled,
        DisplayPrice price,
        boolean allYearsUnlocked,
        List<TaxYear> years
) {

    /** Display-only list price; Stripe remains the source of truth for what is charged. */
    public record DisplayPrice(long amountCents, String currency) {
    }

    public record TaxYear(
            int taxYear,
            long closedTradeCount,
            List<String> symbols,
            TaxYearPassStatus passStatus,
            boolean unlocked,
            boolean purchasable
    ) {
    }
}
