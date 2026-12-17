package com.transactionapi.dto;

import com.transactionapi.constants.TaxReportExportType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * {@code filters} is optional, and none means every closed trade in every year. {@code includeNotes}
 * only affects the trade ledger and is false when omitted. It is a Boolean because Jackson 3 rejects a
 * missing primitive (FAIL_ON_NULL_FOR_PRIMITIVES is on by default).
 */
public record TaxReportExportRequest(
        @NotNull TaxReportExportType reportType,
        @Valid TaxReportFilters filters,
        Boolean includeNotes
) {
}
