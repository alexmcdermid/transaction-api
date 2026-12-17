package com.transactionapi.service;

import com.transactionapi.dto.PositionSummaryRow;
import com.transactionapi.dto.SummaryRow;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.dto.TaxReportSummaryResponse.MarginInterestAccrued;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;
import org.springframework.stereotype.Service;

/**
 * The tax report as a landscape PDF: what it covers, totals, margin interest accrued, the CRA view by tax
 * year in Canadian dollars, the position round-ups, the year or month breakdown, accounts, and the repurchase review count. It shows the same
 * numbers as the JSON summary. Text uses the built-in Helvetica (Windows-1252), so characters outside
 * it, such as CJK account names, do not render.
 */
@Service
public class TaxReportPdfWriter {

    static final String DISCLOSURE = "Exports summarize trades recorded in tradelog. They are not official tax slips, "
            + "tax filings, or tax advice. The tracker's figures are in each trade's recorded currency; the CRA view is "
            + "in Canadian dollars at Bank of Canada daily rates.";

    private static final Font TITLE_FONT = new Font(Font.HELVETICA, 16, Font.BOLD);
    private static final Font HEADING_FONT = new Font(Font.HELVETICA, 11, Font.BOLD);
    private static final Font BODY_FONT = new Font(Font.HELVETICA, 9, Font.NORMAL);
    private static final Font NOTE_FONT = new Font(Font.HELVETICA, 8, Font.ITALIC, Color.DARK_GRAY);
    private static final Font TABLE_HEADER_FONT = new Font(Font.HELVETICA, 7.5f, Font.BOLD);
    private static final Font TABLE_FONT = new Font(Font.HELVETICA, 7.5f, Font.NORMAL);
    private static final Color HEADER_BACKGROUND = new Color(235, 238, 242);
    private static final Color BORDER_COLOR = new Color(210, 214, 220);

    /** {@code generatedOn} is printed under the title. */
    byte[] report(TaxReportSummaryResponse summary, CraTaxReport cra, String filterDescription, LocalDate generatedOn) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Document document = new Document(PageSize.LETTER.rotate(), 36, 36, 36, 36);
        try {
            PdfWriter.getInstance(document, output);
            document.addTitle("Tax report: " + filterDescription);
            document.addCreator("tradelog");
            document.open();
            writeHeader(document, summary, filterDescription, generatedOn);
            if (summary.tradeCount() == 0) {
                document.add(paragraph("No closed trades match these filters.", BODY_FONT, 8));
            } else {
                writeTotals(document, summary.totals());
            }
            writeMarginInterestAccrued(document, summary);
            writeCraView(document, cra);
            if (summary.tradeCount() > 0) {
                writePositions(document, summary.positions());
                if (summary.taxYear() == null) {
                    writeSummaryRows(document, "By year", "Year", summary.years());
                } else {
                    writeSummaryRows(document, "By month", "Month", summary.months());
                }
                writeSummaryRows(document, "By account", "Account", summary.accounts());
                writeSummaryRows(document, "Taxable vs tax-free", "Accounts", summary.taxTreatment());
                writeRepurchaseNote(document, summary.repurchaseFlagCount());
            }
            document.close();
        } catch (DocumentException ex) {
            throw new IllegalStateException("Failed to write PDF report", ex);
        }
        return output.toByteArray();
    }

    private static void writeHeader(
            Document document,
            TaxReportSummaryResponse summary,
            String filterDescription,
            LocalDate generatedOn
    ) {
        document.add(paragraph("Tax report", TITLE_FONT, 0));
        document.add(paragraph(filterDescription, HEADING_FONT, 4));
        String closedTrades = summary.tradeCount() + (summary.tradeCount() == 1 ? " closed trade" : " closed trades");
        if (summary.firstClosedOn() != null && summary.lastClosedOn() != null) {
            closedTrades += ", closed " + summary.firstClosedOn() + " to " + summary.lastClosedOn();
        }
        document.add(paragraph(closedTrades + ". Generated " + generatedOn + ".", BODY_FONT, 2));
        document.add(paragraph(DISCLOSURE, NOTE_FONT, 4));
    }

    private static void writeTotals(Document document, List<SummaryRow> totals) {
        document.add(heading("Totals"));
        PdfPTable table = table(
                new float[] {1, 1, 1, 1, 1, 1.4f, 1.4f, 1.2f, 1.2f, 1.4f},
                "Currency", "Trades", "Winning", "Losing", "Win rate", "Gains", "Losses", "Fees",
                "Margin interest", "Net realized P/L"
        );
        for (SummaryRow row : totals) {
            textCell(table, row.currency().name());
            numberCell(table, String.valueOf(row.tradeCount()));
            numberCell(table, String.valueOf(row.winningTrades()));
            numberCell(table, String.valueOf(row.losingTrades()));
            numberCell(table, winRate(row.winningTrades(), row.losingTrades()));
            numberCell(table, money(row.gains()));
            numberCell(table, money(row.losses()));
            numberCell(table, money(row.fees()));
            numberCell(table, money(row.marginInterest()));
            numberCell(table, money(row.netRealizedPnl()));
        }
        document.add(table);
        document.add(paragraph(
                "Margin interest here is the estimate deducted in each trade's recorded realized P/L, over its whole holding.",
                NOTE_FONT,
                2
        ));
    }

    private static void writeMarginInterestAccrued(Document document, TaxReportSummaryResponse summary) {
        List<MarginInterestAccrued> rows = summary.marginInterestAccrued();
        if (rows.isEmpty()) {
            return;
        }
        boolean allYears = summary.taxYear() == null;
        document.add(heading(allYears ? "Margin interest accrued, all years" : "Margin interest accrued in " + summary.taxYear()));
        PdfPTable table = table(new float[] {1, 1, 1.4f}, "Currency", "Margin trades", "Margin interest");
        table.setWidthPercentage(40);
        table.setHorizontalAlignment(Element.ALIGN_LEFT);
        for (MarginInterestAccrued row : rows) {
            textCell(table, row.currency().name());
            numberCell(table, String.valueOf(row.tradeCount()));
            numberCell(table, money(row.marginInterest()));
        }
        document.add(table);
        document.add(paragraph(
                allYears
                        ? "Estimated from each trade's margin rate over its whole holding."
                        : "Estimated from each trade's margin rate for the days held in " + summary.taxYear()
                                + ", including positions closed in another year.",
                NOTE_FONT,
                2
        ));
    }

    private static void writeCraView(Document document, CraTaxReport cra) {
        if (cra.yearTotals().isEmpty()) {
            return;
        }
        document.add(heading("CRA view by tax year (CAD)"));
        PdfPTable table = table(
                new float[] {0.6f, 1.2f, 1.2f, 1, 1.1f, 1.1f, 1.2f, 1.3f, 1.2f, 1.1f, 1.1f},
                "Year", "Proceeds", "Cost", "Outlays", "Gains", "Losses", "Superficial losses denied",
                "Net capital gain (Schedule 3)", "Tracker lot view net", "Option premiums net", "Margin interest (estimate)"
        );
        for (CraTaxReport.YearTotal total : cra.yearTotals()) {
            textCell(table, String.valueOf(total.year()));
            numberCell(table, money(total.proceedsCad()));
            numberCell(table, money(total.costCad()));
            numberCell(table, money(total.outlaysCad()));
            numberCell(table, money(total.gainsCad()));
            numberCell(table, money(total.lossesCad()));
            numberCell(table, money(total.superficialLossDeniedCad()));
            numberCell(table, money(total.netCapitalGainCad()));
            numberCell(table, money(total.lotViewNetCad()));
            numberCell(table, money(total.optionPremiumNetCad()));
            numberCell(table, money(total.marginInterestCad()));
        }
        document.add(table);
        long deniedLosses = cra.superficialLosses().stream().filter(loss -> loss.deniedCad().signum() > 0).count();
        document.add(paragraph(
                TaxReportXlsxWriter.CRA_VIEW_NOTE + " " + deniedLosses
                        + (deniedLosses == 1 ? " losing sale was" : " losing sales were")
                        + " superficial. "
                        + (cra.usesProvisionalRates() ? TaxReportXlsxWriter.PROVISIONAL_RATES_NOTE + " " : "")
                        + TaxReportXlsxWriter.PREMIUM_NOTE + " " + TaxReportXlsxWriter.MARGIN_NOTE
                        + " The Excel workbook has every row behind these totals.",
                NOTE_FONT,
                2
        ));
    }

    private static void writePositions(Document document, List<PositionSummaryRow> positions) {
        document.add(heading("Positions"));
        PdfPTable table = table(
                new float[] {1, 0.7f, 0.7f, 0.95f, 0.7f, 0.9f, 1, 1, 1.3f, 1.3f, 1.1f, 1.3f, 1.1f, 1.1f, 0.8f},
                "Symbol", "Type", "Side", "Currency", "Trades", "Quantity", "Avg buy", "Avg sell", "Total bought",
                "Total sold", "Fees + interest", "Net realized P/L", "Avg P/L per trade", "Avg P/L per unit",
                "Avg days held"
        );
        for (PositionSummaryRow row : positions) {
            textCell(table, row.symbol());
            textCell(table, row.instrument().singularLabel());
            textCell(table, row.direction().name().charAt(0) + row.direction().name().substring(1).toLowerCase(Locale.ROOT));
            textCell(table, row.currency().name());
            numberCell(table, String.valueOf(row.tradeCount()));
            numberCell(table, row.quantity().toPlainString());
            numberCell(table, price(row.averageBuyPrice()));
            numberCell(table, price(row.averageSellPrice()));
            numberCell(table, money(row.totalBought()));
            numberCell(table, money(row.totalSold()));
            numberCell(table, money(row.fees().add(row.marginInterest())));
            numberCell(table, money(row.netRealizedPnl()));
            numberCell(table, money(row.averageNetPnlPerTrade()));
            numberCell(table, money(row.averageNetPnlPerUnit()));
            numberCell(table, row.averageDaysHeld().toPlainString());
        }
        document.add(table);
        document.add(paragraph(
                "Long positions buy at entry and sell at exit; short positions sell at entry and buy back at exit, so total "
                        + "sold on short options is the premium collected. Quantity is shares or option contracts. Average "
                        + "prices are per share (the quoted option price); P/L per unit is per share or per contract.",
                NOTE_FONT,
                2
        ));
    }

    private static void writeSummaryRows(Document document, String title, String labelHeader, List<SummaryRow> rows) {
        document.add(heading(title));
        PdfPTable table = table(
                new float[] {2.4f, 0.8f, 0.8f, 0.9f, 1.2f, 1.2f, 1.2f, 1.4f},
                labelHeader, "Currency", "Trades", "Win rate", "Gains", "Losses", "Fees + interest", "Net realized P/L"
        );
        for (SummaryRow row : rows) {
            textCell(table, Boolean.TRUE.equals(row.taxFree()) && !"TAX_FREE".equals(row.key())
                    ? row.label() + " (tax-free)"
                    : row.label());
            textCell(table, row.currency().name());
            numberCell(table, String.valueOf(row.tradeCount()));
            numberCell(table, winRate(row.winningTrades(), row.losingTrades()));
            numberCell(table, money(row.gains()));
            numberCell(table, money(row.losses()));
            numberCell(table, money(row.fees().add(row.marginInterest())));
            numberCell(table, money(row.netRealizedPnl()));
        }
        document.add(table);
    }

    private static void writeRepurchaseNote(Document document, int repurchaseFlagCount) {
        if (repurchaseFlagCount == 0) {
            return;
        }
        document.add(heading("Repurchase review"));
        document.add(paragraph(
                (repurchaseFlagCount == 1 ? "1 loss has" : repurchaseFlagCount + " losses have")
                        + " a same-symbol position opened within 30 days. The repurchase review CSV lists each pair for "
                        + "superficial loss or wash sale review. No adjustments are applied.",
                BODY_FONT,
                2
        ));
    }

    private static Paragraph heading(String text) {
        Paragraph heading = paragraph(text, HEADING_FONT, 12);
        heading.setSpacingAfter(4);
        return heading;
    }

    private static Paragraph paragraph(String text, Font font, float spacingBefore) {
        Paragraph paragraph = new Paragraph(text, font);
        paragraph.setSpacingBefore(spacingBefore);
        return paragraph;
    }

    /** A full-width table whose header row repeats on every page it spans. */
    private static PdfPTable table(float[] relativeWidths, String... headers) {
        PdfPTable table = new PdfPTable(relativeWidths);
        table.setWidthPercentage(100);
        table.setHeaderRows(1);
        for (int column = 0; column < headers.length; column++) {
            PdfPCell cell = cell(headers[column], TABLE_HEADER_FONT, column == 0 ? Element.ALIGN_LEFT : Element.ALIGN_RIGHT);
            cell.setBackgroundColor(HEADER_BACKGROUND);
            table.addCell(cell);
        }
        return table;
    }

    private static void textCell(PdfPTable table, String text) {
        table.addCell(cell(text, TABLE_FONT, Element.ALIGN_LEFT));
    }

    private static void numberCell(PdfPTable table, String text) {
        table.addCell(cell(text, TABLE_FONT, Element.ALIGN_RIGHT));
    }

    private static PdfPCell cell(String text, Font font, int horizontalAlignment) {
        PdfPCell cell = new PdfPCell(new Phrase(text, font));
        cell.setHorizontalAlignment(horizontalAlignment);
        cell.setPadding(3);
        cell.setBorder(Rectangle.BOX);
        cell.setBorderColor(BORDER_COLOR);
        cell.setBorderWidth(0.5f);
        return cell;
    }

    /** {@code 1,234.50}: grouped, two decimals, independent of the server locale. */
    static String money(BigDecimal value) {
        DecimalFormat format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.CANADA));
        return format.format(value.setScale(2, RoundingMode.HALF_UP));
    }

    /** Prices keep up to 4 decimals and at least 2: {@code 2.5} -> {@code 2.50}, {@code 0.0125} stays. */
    static String price(BigDecimal value) {
        DecimalFormat format = new DecimalFormat("#,##0.00##", DecimalFormatSymbols.getInstance(Locale.CANADA));
        return format.format(value);
    }

    private static String winRate(int winningTrades, int losingTrades) {
        int decidedTrades = winningTrades + losingTrades;
        if (decidedTrades == 0) {
            return "-";
        }
        return BigDecimal.valueOf(winningTrades * 100L)
                .divide(BigDecimal.valueOf(decidedTrades), 1, RoundingMode.HALF_UP)
                .toPlainString() + "%";
    }
}
