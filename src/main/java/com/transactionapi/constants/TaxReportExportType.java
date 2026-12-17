package com.transactionapi.constants;

/**
 * Tax report CSV exports. The slug names the downloaded file:
 * {@code tradelog-<year or all-years>-<slug>[-<filters>].csv}.
 */
public enum TaxReportExportType {
    TRADE_LEDGER("trade-ledger"),
    DISPOSITIONS("dispositions"),
    ANNUAL_SUMMARY("annual-summary"),
    REPURCHASE_REVIEW("repurchase-review");

    private final String slug;

    TaxReportExportType(String slug) {
        this.slug = slug;
    }

    public String slug() {
        return slug;
    }
}
