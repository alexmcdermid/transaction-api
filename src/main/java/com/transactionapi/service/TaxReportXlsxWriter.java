package com.transactionapi.service;

import com.transactionapi.dto.PositionSummaryRow;
import com.transactionapi.dto.SummaryRow;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.model.Trade;
import com.transactionapi.service.CraTaxReport.CostLedgerRow;
import com.transactionapi.service.CraTaxReport.Disposition;
import com.transactionapi.service.CraTaxReport.LotTrade;
import com.transactionapi.service.CraTaxReport.MarginInterestYear;
import com.transactionapi.service.CraTaxReport.OptionPremium;
import com.transactionapi.service.CraTaxReport.SuperficialLoss;
import com.transactionapi.service.CraTaxReport.YearTotal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.dhatim.fastexcel.Workbook;
import org.dhatim.fastexcel.Worksheet;
import org.springframework.stereotype.Service;

/**
 * The computed tax report as an Excel workbook: the CRA view (Canadian dollars, pooled cost) next to the
 * tracker's lot view, plus the tracker's summary, positions and repurchase review. Numbers are written as
 * numbers with a display format, so they sum and sort in Excel; text is never a formula.
 */
@Service
public class TaxReportXlsxWriter {

    static final String CRA_VIEW_NOTE = "CRA view: Canadian dollars at the Bank of Canada USD/CAD rate of each "
            + "transaction's date. Shares are pooled per symbol at average cost across every taxable account "
            + "(unassigned trades count as taxable); account, asset type, currency and direction filters don't "
            + "apply to it. It assumes trades are on capital account; frequent trading can be business income "
            + "instead.";
    static final String PREMIUM_NOTE = "Written options are recognized net at close, as the tracker records "
            + "them. Under s.49(1) a premium belongs to the year the option was written; the Option premiums sheet "
            + "flags options written in an earlier year.";
    /** Added wherever a report converts an amount dated after the day it ran. */
    static final String PROVISIONAL_RATES_NOTE = "Some trades are dated after the day this report ran, so they "
            + "use the latest published Bank of Canada rate. Those CAD amounts are provisional until their own "
            + "day's rate is published.";
    static final String MARGIN_NOTE = "Margin interest is the tracker's estimate from each trade's margin rate, "
            + "kept apart from gains. Claim the interest your broker actually charged as a carrying charge.";

    private static final String MONEY = "#,##0.00";
    private static final String PRICE = "#,##0.00##";
    private static final String QUANTITY = "#,##0.########";
    private static final String RATE = "0.0000";
    private static final String DATE = "yyyy-mm-dd";

    /** {@code repurchaseReview} null means the review is over its row limit; the sheet says so instead. */
    byte[] workbook(
            TaxReportSummaryResponse summary,
            CraTaxReport cra,
            List<RepurchaseMatch> repurchaseReview,
            long repurchasePairCount,
            ReportAccounts accounts,
            String filterDescription,
            LocalDate generatedOn
    ) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            Workbook workbook = new Workbook(output, "tradelog", "1.0");
            summarySheet(workbook, summary, cra, filterDescription, generatedOn);
            craGainsSheet(workbook, cra.dispositions());
            costLedgerSheet(workbook, cra.costLedger());
            superficialLossSheet(workbook, cra.superficialLosses());
            optionPremiumSheet(workbook, cra.optionPremiums());
            marginInterestSheet(workbook, cra.marginInterest());
            lotViewSheet(workbook, cra.lotView());
            positionsSheet(workbook, summary.positions());
            trackerSummarySheet(workbook, summary);
            repurchaseReviewSheet(workbook, repurchaseReview, repurchasePairCount, accounts);
            ratesSheet(workbook, cra);
            workbook.finish();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write the tax report workbook", ex);
        }
        return output.toByteArray();
    }

    private static void summarySheet(
            Workbook workbook,
            TaxReportSummaryResponse summary,
            CraTaxReport cra,
            String filterDescription,
            LocalDate generatedOn
    ) {
        Sheet sheet = new Sheet(workbook, "Summary");
        sheet.title("Tax report");
        sheet.note(filterDescription);
        sheet.note("Generated " + generatedOn);
        sheet.note(TaxReportPdfWriter.DISCLOSURE);
        sheet.note(CRA_VIEW_NOTE);
        if (cra.usesProvisionalRates()) {
            sheet.note(PROVISIONAL_RATES_NOTE);
        }
        sheet.note(PREMIUM_NOTE);
        sheet.note(MARGIN_NOTE);
        sheet.blank();
        sheet.title("CRA view by tax year (CAD)");
        sheet.header("Year", "Proceeds", "Cost", "Outlays", "Gains", "Losses", "Superficial losses denied",
                "Net capital gain (Schedule 3)", "Tracker lot view net", "Difference", "Option premiums net",
                "Margin interest (estimate)");
        for (YearTotal total : cra.yearTotals()) {
            sheet.row(total.year(), money(total.proceedsCad()), money(total.costCad()), money(total.outlaysCad()),
                    money(total.gainsCad()), money(total.lossesCad()), money(total.superficialLossDeniedCad()),
                    money(total.netCapitalGainCad()), money(total.lotViewNetCad()),
                    money(total.netCapitalGainCad().subtract(total.lotViewNetCad())),
                    money(total.optionPremiumNetCad()), money(total.marginInterestCad()));
        }
        sheet.blank();
        sheet.title("Tracker totals (recorded currency, recorded realized P/L)");
        sheet.header("Currency", "Trades", "Winning", "Losing", "Gains", "Losses", "Fees", "Margin interest",
                "Net realized P/L");
        for (SummaryRow row : summary.totals()) {
            sheet.row(row.currency().name(), row.tradeCount(), row.winningTrades(), row.losingTrades(),
                    money(row.gains()), money(row.losses()), money(row.fees()), money(row.marginInterest()),
                    money(row.netRealizedPnl()));
        }
        sheet.widths(30, 16, 16, 14, 16, 16, 18, 22, 18, 14, 18, 18);
    }

    private static void craGainsSheet(Workbook workbook, List<Disposition> dispositions) {
        Sheet sheet = new Sheet(workbook, "CRA gains");
        sheet.header("Date", "Symbol", "Description", "Kind", "Account", "Proceeds CAD", "Cost CAD", "Outlays CAD",
                "Gain or loss CAD", "Superficial loss denied CAD", "Allowable gain or loss CAD", "Trade ID");
        for (Disposition disposition : dispositions) {
            sheet.row(disposition.date(), disposition.symbol(), disposition.description(), disposition.kind().name(),
                    disposition.accountName(), money(disposition.proceedsCad()), money(disposition.costCad()),
                    money(disposition.outlaysCad()), money(disposition.gainLossCad()),
                    money(disposition.superficialLossDeniedCad()), money(disposition.allowableGainLossCad()),
                    id(disposition.tradeId()));
        }
        sheet.widths(12, 10, 30, 12, 20, 16, 16, 14, 16, 18, 18, 38);
    }

    private static void costLedgerSheet(Workbook workbook, List<CostLedgerRow> ledger) {
        Sheet sheet = new Sheet(workbook, "CRA cost ledger");
        sheet.note("Shares pooled per symbol across taxable accounts, at average cost. Balances are after each row.");
        sheet.header("Symbol", "Date", "Entry", "Account", "Quantity", "Price", "Currency", "CAD per unit",
                "Amount CAD", "Shares held", "Total cost CAD", "Average cost CAD", "Gain or loss CAD", "Trade ID");
        for (CostLedgerRow row : ledger) {
            sheet.row(row.symbol(), row.date(), row.entry().name(), row.accountName(), quantity(row.quantity()),
                    price(row.price()), row.currency() != null ? row.currency().name() : null, rate(row.cadPerUnit()),
                    money(row.amountCad()), quantity(row.sharesHeld()), money(row.totalCostCad()),
                    price(row.averageCostCad()), money(row.gainLossCad()), id(row.tradeId()));
        }
        sheet.widths(10, 12, 24, 20, 12, 12, 10, 12, 16, 12, 16, 16, 16, 38);
    }

    private static void superficialLossSheet(Workbook workbook, List<SuperficialLoss> losses) {
        Sheet sheet = new Sheet(workbook, "Superficial losses");
        sheet.note("Each losing share sale, checked against shares bought from 30 days before to 30 days after it "
                + "and held at the end of day 30, in any account. Denied = loss x min(sold, bought, held) / sold.");
        sheet.header("Sale date", "Symbol", "Shares sold", "Loss CAD", "Shares bought within 30 days",
                "Shares held after day 30", "Denied CAD", "Where the denied loss went", "Trade ID");
        for (SuperficialLoss loss : losses) {
            sheet.row(loss.saleDate(), loss.symbol(), quantity(loss.sharesSold()), money(loss.lossCad()),
                    quantity(loss.sharesBoughtInWindow()), quantity(loss.sharesHeldAfterWindow()),
                    money(loss.deniedCad()), loss.addedTo(), id(loss.tradeId()));
        }
        sheet.widths(12, 10, 12, 14, 16, 16, 14, 60, 38);
    }

    private static void optionPremiumSheet(Workbook workbook, List<OptionPremium> premiums) {
        Sheet sheet = new Sheet(workbook, "Option premiums");
        sheet.note(PREMIUM_NOTE);
        sheet.header("Written", "Closed", "Symbol", "Description", "Outcome", "Premium CAD", "Cost to close CAD",
                "Fees CAD", "Net CAD", "Written in an earlier year", "Note", "Trade ID");
        for (OptionPremium premium : premiums) {
            sheet.row(premium.writtenOn(), premium.closedOn(), premium.symbol(), premium.description(),
                    premium.outcome().name(), money(premium.premiumCad()), money(premium.closingCostCad()),
                    money(premium.feesCad()), money(premium.netCad()), premium.writtenInEarlierYear(), premium.note(),
                    id(premium.tradeId()));
        }
        sheet.widths(12, 12, 10, 30, 14, 14, 16, 12, 14, 14, 56, 38);
    }

    private static void marginInterestSheet(Workbook workbook, List<MarginInterestYear> rows) {
        Sheet sheet = new Sheet(workbook, "Margin interest");
        sheet.note(MARGIN_NOTE + " USD amounts use the year's average Bank of Canada rate.");
        sheet.header("Year", "Currency", "Margin trades", "Interest", "CAD per unit (year average)", "Interest CAD");
        for (MarginInterestYear row : rows) {
            sheet.row(row.year(), row.currency().name(), row.tradeCount(), money(row.interest()),
                    rate(row.cadPerUnit()), money(row.interestCad()));
        }
        sheet.widths(8, 10, 14, 14, 24, 14);
    }

    private static void lotViewSheet(Workbook workbook, List<LotTrade> lots) {
        Sheet sheet = new Sheet(workbook, "Lot view");
        sheet.note("The tracker's view: each recorded round trip is its own lot. Tax-free accounts are listed but "
                + "left out of the CRA totals.");
        sheet.header("Closed", "Opened", "Symbol", "Description", "Direction", "Account", "Tax-free", "Currency",
                "Proceeds", "Cost", "Fees", "Gain or loss", "Proceeds CAD", "Cost CAD", "Outlays CAD",
                "Gain or loss CAD", "Recorded realized P/L", "Trade ID");
        for (LotTrade lot : lots) {
            Trade trade = lot.trade();
            TradeLots.Lot recorded = TradeLots.lot(trade);
            sheet.row(trade.getClosedAt(), trade.getOpenedAt(), trade.getSymbol(), TradeLots.description(trade),
                    trade.getDirection().name(), lot.accountName(), lot.taxFree(), trade.getCurrency().name(),
                    money(recorded.proceeds()), money(recorded.cost()), money(recorded.outlays()),
                    money(recorded.gainLoss()), money(lot.proceedsCad()), money(lot.costCad()),
                    money(lot.outlaysCad()), money(lot.gainLossCad()), money(trade.getRealizedPnl()), id(trade.getId()));
        }
        sheet.widths(12, 12, 10, 30, 10, 20, 9, 9, 14, 14, 10, 14, 14, 14, 12, 16, 18, 38);
    }

    private static void positionsSheet(Workbook workbook, List<PositionSummaryRow> positions) {
        Sheet sheet = new Sheet(workbook, "Positions");
        sheet.note("Round-up per symbol, instrument and side, in the recorded currency. Shorts sell at entry and buy "
                + "back at exit, so total sold on short options is the premium collected.");
        sheet.header("Symbol", "Instrument", "Direction", "Currency", "Trades", "Winning", "Losing", "Quantity",
                "Average buy", "Average sell", "Total bought", "Total sold", "Fees", "Margin interest",
                "Net realized P/L", "Average P/L per trade", "Average P/L per unit", "Average days held");
        for (PositionSummaryRow row : positions) {
            sheet.row(row.symbol(), row.instrument().name(), row.direction().name(), row.currency().name(),
                    row.tradeCount(), row.winningTrades(), row.losingTrades(), quantity(row.quantity()),
                    price(row.averageBuyPrice()), price(row.averageSellPrice()), money(row.totalBought()),
                    money(row.totalSold()), money(row.fees()), money(row.marginInterest()),
                    money(row.netRealizedPnl()), money(row.averageNetPnlPerTrade()),
                    money(row.averageNetPnlPerUnit()), new Cell(row.averageDaysHeld(), "0.0"));
        }
        sheet.widths(10, 12, 10, 9, 8, 9, 8, 12, 12, 12, 14, 14, 10, 14, 16, 18, 18, 16);
    }

    private static void trackerSummarySheet(Workbook workbook, TaxReportSummaryResponse summary) {
        Sheet sheet = new Sheet(workbook, "Tracker summary");
        sheet.note("The tracker's summary in each trade's recorded currency, using recorded realized P/L.");
        sheet.header("Section", "Key", "Label", "Currency", "Tax-free", "Trades", "Winning", "Losing", "Gains",
                "Losses", "Fees", "Margin interest", "Net realized P/L");
        summarySection(sheet, "TOTAL", summary.totals());
        summarySection(sheet, "YEAR", summary.years());
        summarySection(sheet, "MONTH", summary.months());
        summarySection(sheet, "ACCOUNT", summary.accounts());
        summarySection(sheet, "SYMBOL", summary.symbols());
        summarySection(sheet, "ASSET_TYPE", summary.assetTypes());
        summarySection(sheet, "TAX_TREATMENT", summary.taxTreatment());
        sheet.widths(14, 38, 24, 9, 9, 8, 9, 8, 14, 14, 10, 14, 16);
    }

    private static void summarySection(Sheet sheet, String section, List<SummaryRow> rows) {
        for (SummaryRow row : rows) {
            sheet.row(section, row.key(), row.label(), row.currency().name(), row.taxFree(), row.tradeCount(),
                    row.winningTrades(), row.losingTrades(), money(row.gains()), money(row.losses()),
                    money(row.fees()), money(row.marginInterest()), money(row.netRealizedPnl()));
        }
    }

    private static void repurchaseReviewSheet(
            Workbook workbook,
            List<RepurchaseMatch> matches,
            long pairCount,
            ReportAccounts accounts
    ) {
        Sheet sheet = new Sheet(workbook, "Repurchase review");
        sheet.note("Taxable losses with a same-symbol position, of any instrument, opened within 30 days. A review "
                + "list only: no adjustments are applied here; see Superficial losses for the CRA check on shares.");
        if (matches == null) {
            sheet.note("This review would list " + pairCount + " pairs, over the limit of "
                    + TaxReportService.MAX_REPURCHASE_REVIEW_ROWS + ". Narrow it by tax year, account or symbol.");
            return;
        }
        sheet.header("Loss trade ID", "Symbol", "Loss closed", "Loss currency", "Loss", "Loss account",
                "Match trade ID", "Match asset type", "Match direction", "Match opened", "Match account",
                "Match account tax-free", "Days from loss", "Possible same position");
        for (RepurchaseMatch match : matches) {
            Trade loss = match.lossTrade();
            Trade candidate = match.matchTrade();
            sheet.row(id(loss.getId()), loss.getSymbol(), loss.getClosedAt(), loss.getCurrency().name(),
                    money(loss.getRealizedPnl()), accounts.name(loss.getAccountId()), id(candidate.getId()),
                    candidate.getAssetType().name(), candidate.getDirection().name(), candidate.getOpenedAt(),
                    accounts.name(candidate.getAccountId()), accounts.isTaxFree(candidate.getAccountId()),
                    match.daysFromLoss(), match.possibleSamePosition());
        }
        sheet.widths(38, 10, 12, 9, 12, 20, 38, 12, 12, 12, 20, 12, 12, 14);
    }

    private static void ratesSheet(Workbook workbook, CraTaxReport cra) {
        Sheet sheet = new Sheet(workbook, "USD-CAD rates");
        sheet.note("Bank of Canada daily USD/CAD (series FXUSDCAD), Canadian dollars per US dollar. Days without a "
                + "rate use the latest earlier business day; days after " + cra.ratesAsOf() + ", when this report "
                + "ran, use the latest published rate. Source: Bank of Canada.");
        sheet.header("Date", "CAD per USD", "Rate");
        cra.ratesUsed().forEach((date, rate) -> sheet.row(
                date, rate(rate), date.isAfter(cra.ratesAsOf()) ? "Provisional: latest published" : "Published"));
        sheet.widths(12, 14, 28);
    }

    private static Cell money(BigDecimal value) {
        return new Cell(value, MONEY);
    }

    private static Cell price(BigDecimal value) {
        return new Cell(value, PRICE);
    }

    private static Cell quantity(BigDecimal value) {
        return new Cell(value, QUANTITY);
    }

    private static Cell rate(BigDecimal value) {
        return new Cell(value, RATE);
    }

    private static String id(UUID id) {
        return id != null ? id.toString() : null;
    }

    /** A number and its display format. */
    private record Cell(BigDecimal value, String format) {
    }

    /** Writes one worksheet top to bottom; the first header row stays frozen while scrolling. */
    private static final class Sheet {
        private final Worksheet worksheet;
        private int row;
        private boolean frozen;

        Sheet(Workbook workbook, String name) {
            this.worksheet = workbook.newWorksheet(name);
        }

        void title(String text) {
            worksheet.value(row, 0, text);
            worksheet.style(row, 0).bold().set();
            row++;
        }

        void note(String text) {
            worksheet.value(row++, 0, text);
        }

        void blank() {
            row++;
        }

        void header(String... names) {
            for (int column = 0; column < names.length; column++) {
                worksheet.value(row, column, names[column]);
                worksheet.style(row, column).bold().fillColor("E9EDF2").wrapText(true).set();
            }
            if (!frozen) {
                worksheet.freezePane(0, row + 1);
                frozen = true;
            }
            row++;
        }

        void row(Object... cells) {
            for (int column = 0; column < cells.length; column++) {
                Object cell = cells[column];
                switch (cell) {
                    case null -> {
                    }
                    case Cell number when number.value() == null -> {
                    }
                    case Cell number -> {
                        worksheet.value(row, column, number.value());
                        worksheet.style(row, column).format(number.format()).set();
                    }
                    case LocalDate date -> {
                        worksheet.value(row, column, date);
                        worksheet.style(row, column).format(DATE).set();
                    }
                    case Number number -> worksheet.value(row, column, number);
                    case Boolean flag -> worksheet.value(row, column, flag);
                    default -> worksheet.value(row, column, cell.toString());
                }
            }
            row++;
        }

        void widths(double... widths) {
            for (int column = 0; column < widths.length; column++) {
                worksheet.width(column, widths[column]);
            }
        }
    }
}
