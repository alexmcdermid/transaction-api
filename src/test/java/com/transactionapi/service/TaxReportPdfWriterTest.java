package com.transactionapi.service;

import static com.transactionapi.service.ReportFixtures.account;
import static com.transactionapi.service.ReportFixtures.trade;
import static org.assertj.core.api.Assertions.assertThat;

import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.model.Account;
import com.transactionapi.model.Trade;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;

class TaxReportPdfWriterTest {

    private static final LocalDate GENERATED_ON = LocalDate.of(2026, 2, 1);

    private final TaxReportPdfWriter writer = new TaxReportPdfWriter();
    private final Account tfsa = account("TFSA", true);
    private final ReportAccounts reportAccounts = ReportAccounts.of(List.of(tfsa));

    @Test
    void reportShowsWhatItCoversTheTotalsMarginAndPositions() throws IOException {
        // 1000 notional at 36.5% accrues 1.00 a day: 10 days fall in 2025.
        Trade marginStock = trade("MSFT").quantity("10").prices("100.00", "110.00").marginRate("36.50")
                .heldBetween(LocalDate.of(2024, 12, 22), LocalDate.of(2025, 1, 11)).build();
        Trade shortCall = trade("AAPL").account(tfsa).option(OptionType.CALL, "150", LocalDate.of(2025, 6, 20))
                .direction(TradeDirection.SHORT).quantity("2").prices("3.10", "1.10").build();
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(
                2025, List.of(marginStock, shortCall), List.of(marginStock), reportAccounts, 1);

        byte[] pdf = writer.report(summary, cra(2025, List.of(marginStock, shortCall)), "2025 · All accounts · AAPL, MSFT",
                GENERATED_ON);

        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        String text = text(pdf);
        assertThat(text)
                .contains("Tax report")
                .contains("2025 · All accounts · AAPL, MSFT")
                .contains("2 closed trades, closed 2025-01-11 to 2025-06-02. Generated 2026-02-01.")
                .contains("They are not official tax slips")
                .contains("Totals")
                .contains("Margin interest accrued in 2025")
                .contains("CRA view by tax year (CAD)")
                .contains("Net capital gain (Schedule 3)")
                .contains("Positions")
                .contains("AAPL Call Short USD 1 2 1.10 3.10 220.00 620.00 0.00 400.00 400.00 200.00 0.0")
                .contains("By month")
                .contains("TFSA (tax-free)")
                .contains("1 loss has a same-symbol position opened within 30 days");
        assertThat(text).doesNotContain("By year");
    }

    @Test
    void allYearsReportBreaksDownByYear() throws IOException {
        Trade apple = trade("AAPL").build();
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(null, List.of(apple), List.of(), reportAccounts, 0);

        String text = text(writer.report(summary, cra(null, List.of(apple)), "All years · All accounts · All symbols",
                GENERATED_ON));

        assertThat(text).contains("By year").doesNotContain("By month").doesNotContain("Repurchase review");
    }

    @Test
    void reportWithoutTradesSaysSo() throws IOException {
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(2025, List.of(), List.of(), reportAccounts, 0);

        String text = text(writer.report(summary, cra(2025, List.of()), "2025 · All accounts · NVDA", GENERATED_ON));

        assertThat(text).contains("No closed trades match these filters.").doesNotContain("Positions");
    }

    @Test
    void moneyAndPricesIgnoreTheServerLocale() {
        assertThat(TaxReportPdfWriter.money(new BigDecimal("-1980.1"))).isEqualTo("-1,980.10");
        assertThat(TaxReportPdfWriter.price(new BigDecimal("2.5"))).isEqualTo("2.50");
        assertThat(TaxReportPdfWriter.price(new BigDecimal("0.0125"))).isEqualTo("0.0125");
    }

    /** The CRA view of the same trades at a flat 1.35 CAD per USD. */
    private CraTaxReport cra(Integer taxYear, List<Trade> trades) {
        java.util.NavigableMap<LocalDate, BigDecimal> rates = new java.util.TreeMap<>();
        for (LocalDate date = LocalDate.of(2024, 1, 1); date.isBefore(LocalDate.of(2026, 1, 1)); date = date.plusDays(1)) {
            rates.put(date, new BigDecimal("1.3500"));
        }
        return CraTaxCalculator.compute(taxYear, trades, reportAccounts, OptionOutcomes.infer(trades),
                new UsdCadRates.RateTable(rates, LocalDate.of(2026, 1, 15)));
    }

    private static String text(byte[] pdf) throws IOException {
        PdfReader reader = new PdfReader(pdf);
        PdfTextExtractor extractor = new PdfTextExtractor(reader);
        StringBuilder text = new StringBuilder();
        for (int page = 1; page <= reader.getNumberOfPages(); page++) {
            text.append(extractor.getTextFromPage(page)).append('\n');
        }
        reader.close();
        return text.toString().replaceAll("\\s+", " ");
    }
}
