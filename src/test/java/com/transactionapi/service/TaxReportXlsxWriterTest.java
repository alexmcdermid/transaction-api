package com.transactionapi.service;

import static com.transactionapi.service.ReportFixtures.account;
import static com.transactionapi.service.ReportFixtures.trade;
import static org.assertj.core.api.Assertions.assertThat;

import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.model.Account;
import com.transactionapi.model.Trade;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.dhatim.fastexcel.reader.ReadableWorkbook;
import org.dhatim.fastexcel.reader.Row;
import org.junit.jupiter.api.Test;

class TaxReportXlsxWriterTest {

    private final TaxReportXlsxWriter writer = new TaxReportXlsxWriter();
    private final Account margin = account("=Margin", false);
    private final ReportAccounts accounts = ReportAccounts.of(List.of(margin));

    @Test
    void workbookHoldsTheCraViewNextToTheTrackersLotView() throws IOException {
        Trade shares = trade("AAPL").currency(Currency.CAD).account(margin).quantity("100").prices("50.00", "55.00")
                .heldBetween(LocalDate.of(2025, 1, 2), LocalDate.of(2025, 2, 21)).build();
        Trade call = trade("AAPL").currency(Currency.CAD).account(margin).option(OptionType.CALL, "55", LocalDate.of(2025, 2, 21))
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0")
                .heldBetween(LocalDate.of(2025, 1, 3), LocalDate.of(2025, 2, 21)).build();
        List<Trade> trades = List.of(shares, call);
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(2025, trades, List.of(), accounts, 0);
        CraTaxReport cra = CraTaxCalculator.compute(2025, trades, accounts, OptionOutcomes.infer(trades), flatRate());

        byte[] xlsx = writer.workbook(summary, cra, List.of(), 0, accounts, "2025 · =Margin · AAPL", LocalDate.of(2026, 1, 15));

        try (ReadableWorkbook workbook = new ReadableWorkbook(new ByteArrayInputStream(xlsx))) {
            List<Row> summaryRows = workbook.getFirstSheet().read();
            assertThat(summaryRows.get(1).getCellAsString(0)).contains("2025 · =Margin · AAPL");
            Row year = rowAfter(summaryRows, "Year");
            assertThat(year.getCellAsNumber(0).orElseThrow()).isEqualByComparingTo("2025");
            // Assigned call: the 200 premium is part of the 5700 share proceeds, so the CRA and lot views agree.
            assertThat(year.getCellAsNumber(1).orElseThrow()).isEqualByComparingTo("5700.00");
            assertThat(year.getCellAsNumber(7).orElseThrow()).isEqualByComparingTo("700.00");
            assertThat(year.getCellAsNumber(8).orElseThrow()).isEqualByComparingTo("700.00");
            assertThat(year.getCellAsNumber(9).orElseThrow()).isEqualByComparingTo("0.00");

            List<Row> premiums = workbook.getSheets().filter(sheet -> sheet.getName().equals("Option premiums"))
                    .findFirst().orElseThrow().read();
            Row assigned = rowAfter(premiums, "Written");
            assertThat(assigned.getCellAsString(4)).contains("ASSIGNED");
            assertThat(assigned.getCellAsString(10)).contains("Premium added to the proceeds of the AAPL shares sold 2025-02-21");

            List<Row> lots = workbook.getSheets().filter(sheet -> sheet.getName().equals("Lot view"))
                    .findFirst().orElseThrow().read();
            // Text that looks like a formula stays text.
            assertThat(rowAfter(lots, "Closed").getCellAsString(5)).contains("=Margin");
        }
    }

    @Test
    void anOversizedRepurchaseReviewIsANoteInsteadOfRows() throws IOException {
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(2025, List.of(), List.of(), accounts, 0);
        CraTaxReport cra = CraTaxCalculator.compute(2025, List.of(), accounts, OptionOutcomes.infer(List.of()), flatRate());

        byte[] xlsx = writer.workbook(summary, cra, null, 250_000, accounts, "2025", LocalDate.of(2026, 1, 15));

        try (ReadableWorkbook workbook = new ReadableWorkbook(new ByteArrayInputStream(xlsx))) {
            List<Row> review = workbook.getSheets().filter(sheet -> sheet.getName().equals("Repurchase review"))
                    .findFirst().orElseThrow().read();
            assertThat(review).hasSize(2);
            assertThat(review.get(1).getCellAsString(0))
                    .contains("This review would list 250000 pairs, over the limit of 100000. Narrow it by tax year, account or symbol.");
        }
    }

    private static Row rowAfter(List<Row> rows, String firstHeader) {
        for (int index = 0; index < rows.size() - 1; index++) {
            if (rows.get(index).getCellAsString(0).orElse("").equals(firstHeader)) {
                return rows.get(index + 1);
            }
        }
        throw new AssertionError("No header row starting with " + firstHeader);
    }

    @Test
    void ratesForDaysAfterTheReportRanAreMarkedProvisional() throws IOException {
        Trade usd = trade("MSFT").account(margin).quantity("10").prices("100.00", "110.00")
                .heldBetween(LocalDate.of(2025, 6, 27), LocalDate.of(2025, 8, 1)).build();
        NavigableMap<LocalDate, BigDecimal> published = new TreeMap<>();
        published.put(LocalDate.of(2025, 6, 27), new BigDecimal("1.3000"));
        List<Trade> trades = List.of(usd);
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(2025, trades, List.of(), accounts, 0);
        CraTaxReport cra = CraTaxCalculator.compute(2025, trades, accounts, OptionOutcomes.infer(trades),
                new UsdCadRates.RateTable(published, LocalDate.of(2025, 6, 30)));

        byte[] xlsx = writer.workbook(summary, cra, List.of(), 0, accounts, "2025", LocalDate.of(2025, 6, 30));

        try (ReadableWorkbook workbook = new ReadableWorkbook(new ByteArrayInputStream(xlsx))) {
            assertThat(workbook.getFirstSheet().read()).anySatisfy(row ->
                    assertThat(row.getCellAsString(0)).contains(TaxReportXlsxWriter.PROVISIONAL_RATES_NOTE));
            List<Row> rates = workbook.getSheets().filter(sheet -> sheet.getName().equals("USD-CAD rates"))
                    .findFirst().orElseThrow().read();
            Row bought = rowAfter(rates, "Date");
            assertThat(bought.getCellAsString(2)).contains("Published");
            Row sold = rates.get(rates.indexOf(bought) + 1);
            assertThat(sold.getCellAsNumber(1).orElseThrow()).isEqualByComparingTo("1.3000");
            assertThat(sold.getCellAsString(2)).contains("Provisional: latest published");
        }
    }

    private static UsdCadRates.RateTable flatRate() {
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        for (LocalDate date = LocalDate.of(2025, 1, 1); date.isBefore(LocalDate.of(2026, 1, 1)); date = date.plusDays(1)) {
            rates.put(date, new BigDecimal("1.3500"));
        }
        return new UsdCadRates.RateTable(rates, LocalDate.of(2026, 1, 15));
    }
}
