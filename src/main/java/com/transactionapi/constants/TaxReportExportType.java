package com.transactionapi.constants;

/**
 * Tax report exports. The slug and extension name the downloaded file:
 * {@code tradelog-<year or all-years>-<slug>[-<filters>].<extension>}.
 */
public enum TaxReportExportType {
    TRADE_LEDGER("trade-ledger", ExportFormat.CSV),
    DISPOSITIONS("dispositions", ExportFormat.CSV),
    ANNUAL_SUMMARY("annual-summary", ExportFormat.CSV),
    POSITION_SUMMARY("position-summary", ExportFormat.CSV),
    REPURCHASE_REVIEW("repurchase-review", ExportFormat.CSV),
    PDF_REPORT("report", ExportFormat.PDF);

    private final String slug;
    private final ExportFormat format;

    TaxReportExportType(String slug, ExportFormat format) {
        this.slug = slug;
        this.format = format;
    }

    public String slug() {
        return slug;
    }

    public ExportFormat format() {
        return format;
    }

    public enum ExportFormat {
        CSV("csv", "text/csv;charset=UTF-8"),
        PDF("pdf", "application/pdf");

        private final String fileExtension;
        private final String contentType;

        ExportFormat(String fileExtension, String contentType) {
            this.fileExtension = fileExtension;
            this.contentType = contentType;
        }

        public String fileExtension() {
            return fileExtension;
        }

        public String contentType() {
            return contentType;
        }
    }
}
