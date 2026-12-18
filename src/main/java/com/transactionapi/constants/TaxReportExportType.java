package com.transactionapi.constants;

/**
 * Tax report exports: raw CSVs (transactions, the trade ledger, and its closed and open trades as of today)
 * and computed reports (the Excel workbook and the PDF). The slug and extension name the downloaded file:
 * {@code tradelog-<year or all-years>-<slug>[-<filters>].<extension>}.
 */
public enum TaxReportExportType {
    TRANSACTIONS("transactions", ExportFormat.CSV),
    TRADE_LEDGER("trade-ledger", ExportFormat.CSV),
    CLOSED_TRADES("closed-trades", ExportFormat.CSV),
    OPEN_TRADES("open-trades", ExportFormat.CSV),
    WORKBOOK("workbook", ExportFormat.XLSX),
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
        XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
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
