package com.transactionapi.dto;

import com.transactionapi.constants.TaxReportExportType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

/**
 * {@code filters} is optional, and none means every trade in every year. {@code includeNotes} only affects
 * the trade ledger, closed trades and open trades. {@code today} and {@code includeTradesClosingToday} only
 * affect closed and open trades, which require {@code today}: the caller's local date, since the server's
 * can already be tomorrow. Flags are false when omitted. They are Booleans because Jackson 3 rejects a missing
 * primitive (FAIL_ON_NULL_FOR_PRIMITIVES is on by default).
 */
public record TaxReportExportRequest(
        @NotNull TaxReportExportType reportType,
        @Valid TaxReportFilters filters,
        Boolean includeNotes,
        LocalDate today,
        Boolean includeTradesClosingToday
) {
}
