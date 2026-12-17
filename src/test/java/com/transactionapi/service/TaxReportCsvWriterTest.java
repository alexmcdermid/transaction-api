package com.transactionapi.service;

import static com.transactionapi.service.ReportFixtures.account;
import static com.transactionapi.service.ReportFixtures.trade;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Account;
import com.transactionapi.model.Trade;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.Test;

class TaxReportCsvWriterTest {

    private static final String TRADE_LEDGER_HEADER = "trade_id,account_id,account_name,account_tax_free,symbol,"
            + "asset_type,option_type,strike_price,expiry_date,currency,direction,quantity,entry_price,exit_price,fees,"
            + "margin_rate,margin_interest,opened_at,closed_at,gross_pnl,recorded_realized_pnl,notes,created_at,updated_at";
    private static final String TRANSACTIONS_HEADER = "transaction_id,trade_id,date,action,account_id,account_name,"
            + "account_tax_free,symbol,asset_type,option_type,strike_price,expiry_date,currency,quantity,price,multiplier,"
            + "gross_amount,fees,related_trade_id";

    private final TaxReportCsvWriter writer = new TaxReportCsvWriter();
    private final Account ibkr = account("IBKR", false);
    private final Account tfsa = account("Wealthsimple TFSA", true);
    private final ReportAccounts reportAccounts = ReportAccounts.of(List.of(ibkr, tfsa));

    @Test
    void emptyResultsAreTheExactHeaderRowOnly() {
        assertThat(writer.tradeLedger(List.of(), reportAccounts, true)).isEqualTo(TRADE_LEDGER_HEADER + "\r\n");
        assertThat(writer.transactions(List.of(), reportAccounts)).isEqualTo(TRANSACTIONS_HEADER + "\r\n");
    }

    @Test
    void tradeLedgerWritesEachTradeAsRecorded() {
        Trade shortPut = trade("AAPL").account(ibkr)
                .option(OptionType.PUT, "100.0000", LocalDate.of(2025, 6, 20))
                .direction(TradeDirection.SHORT).quantity("2.0000000000").prices("3.1000", "1.1000")
                .fees("4.00").marginRate("5.0000").heldBetween(LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 31))
                .auditTimestamps(Instant.parse("2025-05-31T20:15:30Z"), Instant.parse("2025-06-01T08:00:00.123456Z"))
                .build();
        Trade unassignedStock = trade("SHOP").currency(Currency.CAD).quantity("10").prices("80.00", "81.00").build();

        List<CSVRecord> records = parse(writer.tradeLedger(List.of(shortPut, unassignedStock), reportAccounts, false));

        CSVRecord option = records.get(0);
        assertThat(option.get("trade_id")).isEqualTo(shortPut.getId().toString());
        assertThat(option.get("account_id")).isEqualTo(ibkr.getId().toString());
        assertThat(option.get("account_name")).isEqualTo("IBKR");
        assertThat(option.get("account_tax_free")).isEqualTo("false");
        assertThat(option.get("symbol")).isEqualTo("AAPL");
        assertThat(option.get("asset_type")).isEqualTo("OPTION");
        assertThat(option.get("option_type")).isEqualTo("PUT");
        assertThat(option.get("strike_price")).isEqualTo("100");
        assertThat(option.get("expiry_date")).isEqualTo("2025-06-20");
        assertThat(option.get("currency")).isEqualTo("USD");
        assertThat(option.get("direction")).isEqualTo("SHORT");
        assertThat(option.get("quantity")).isEqualTo("2");
        assertThat(option.get("entry_price")).isEqualTo("3.1");
        assertThat(option.get("exit_price")).isEqualTo("1.1");
        assertThat(option.get("fees")).isEqualTo("4.00");
        assertThat(option.get("margin_rate")).isEqualTo("5");
        assertThat(option.get("margin_interest")).isEqualTo("2.55");
        assertThat(option.get("opened_at")).isEqualTo("2025-05-01");
        assertThat(option.get("closed_at")).isEqualTo("2025-05-31");
        assertThat(option.get("gross_pnl")).isEqualTo("400.00");
        assertThat(option.get("recorded_realized_pnl")).isEqualTo("393.45");
        assertThat(option.get("notes")).isEmpty();
        assertThat(option.get("created_at")).isEqualTo("2025-05-31T20:15:30Z");
        assertThat(option.get("updated_at")).isEqualTo("2025-06-01T08:00:00.123456Z");

        CSVRecord stock = records.get(1);
        assertThat(stock.get("account_id")).isEmpty();
        assertThat(stock.get("account_name")).isEqualTo("Unassigned");
        assertThat(stock.get("account_tax_free")).isEqualTo("false");
        assertThat(stock.get("option_type")).isEmpty();
        assertThat(stock.get("strike_price")).isEmpty();
        assertThat(stock.get("expiry_date")).isEmpty();
        assertThat(stock.get("currency")).isEqualTo("CAD");
        assertThat(stock.get("gross_pnl")).isEqualTo("10.00");
        assertThat(stock.get("margin_interest")).isEqualTo("0.00");
    }

    @Test
    void tradeLedgerGrossPnlIsExactWithAtLeastTwoDecimals() {
        Trade fractional = trade("XYZ").quantity("3").prices("10.0001", "10.0004").build();
        Trade whole = trade("XYZ").quantity("5").prices("10.00", "20.00").build();

        List<CSVRecord> records = parse(writer.tradeLedger(List.of(fractional, whole), reportAccounts, false));

        assertThat(records.get(0).get("gross_pnl")).isEqualTo("0.0009");
        assertThat(records.get(0).get("recorded_realized_pnl")).isEqualTo("0.00");
        assertThat(records.get(1).get("gross_pnl")).isEqualTo("50.00");
    }

    @Test
    void notesStayBlankUnlessIncludeNotes() {
        Trade withNotes = trade("AAPL").notes("covered call").build();

        CSVRecord withoutNotes = parse(writer.tradeLedger(List.of(withNotes), reportAccounts, false)).getFirst();
        CSVRecord includingNotes = parse(writer.tradeLedger(List.of(withNotes), reportAccounts, true)).getFirst();

        assertThat(withoutNotes.isMapped("notes")).isTrue();
        assertThat(withoutNotes.get("notes")).isEmpty();
        assertThat(includingNotes.get("notes")).isEqualTo("covered call");
    }

    @Test
    void textGuardPrefixesEveryFormulaTrigger() {
        assertThat(List.of("=1+2", "+1", "-1", "@A1", "\tx", "\rx", "\nx"))
                .allSatisfy(value -> assertThat(TaxReportCsvWriter.text(value)).isEqualTo("'" + value));
        assertThat(TaxReportCsvWriter.text("AAPL")).isEqualTo("AAPL");
        assertThat(TaxReportCsvWriter.text("1-800")).isEqualTo("1-800");
        assertThat(TaxReportCsvWriter.text("")).isEmpty();
        assertThat(TaxReportCsvWriter.text(null)).isEmpty();
    }

    @Test
    void commasQuotesAndNewlinesAreQuotedByCommonsCsv() {
        String notes = "He said \"sell\", then\nleft";
        Trade trade = trade("AAPL").notes(notes).build();

        String csv = writer.tradeLedger(List.of(trade), reportAccounts, true);

        assertThat(csv).contains(",\"He said \"\"sell\"\", then\nleft\",");
        assertThat(csv).endsWith("\r\n");
        assertThat(parse(csv).getFirst().get("notes")).isEqualTo(notes);
    }

    @Test
    void ledgerGrossPnlIsExactSoItReconcilesWithRecordedPnlToTheCent() {
        // 0.5 shares up 0.01 earn 0.005 gross; after a 0.01 fee TradeService records -0.005, half-up to -0.01.
        Trade halfCent = trade("XYZ").quantity("0.5").prices("10.00", "10.01").fees("0.01").build();

        CSVRecord row = parse(writer.tradeLedger(List.of(halfCent), reportAccounts, false)).getFirst();

        assertThat(row.get("gross_pnl")).isEqualTo("0.005");
        assertThat(row.get("fees")).isEqualTo("0.01");
        assertThat(row.get("recorded_realized_pnl")).isEqualTo("-0.01");
        assertThat(new BigDecimal(row.get("gross_pnl"))
                .subtract(new BigDecimal(row.get("fees")))
                .subtract(new BigDecimal(row.get("margin_interest")))
                .setScale(2, java.math.RoundingMode.HALF_UP))
                .isEqualByComparingTo(row.get("recorded_realized_pnl"));
    }

    @Test
    void transactionsListBothSidesOfEachTradeWithTheFeeOnTheClose() {
        Trade longShares = trade("AAPL").account(ibkr).quantity("10").prices("150.25", "155.75").fees("1.00")
                .heldBetween(LocalDate.of(2025, 3, 3), LocalDate.of(2025, 3, 10)).build();
        Trade shortShares = trade("QQQ").currency(Currency.CAD).direction(TradeDirection.SHORT).quantity("0.5")
                .prices("300.00", "290.00").heldBetween(LocalDate.of(2025, 3, 4), LocalDate.of(2025, 3, 4)).build();
        Trade boughtCall = trade("SPY").account(tfsa).option(OptionType.CALL, "500", LocalDate.of(2025, 4, 17))
                .quantity("2").prices("1.25", "2.10").heldBetween(LocalDate.of(2025, 3, 5), LocalDate.of(2025, 3, 6)).build();
        List<Trade> trades = List.of(longShares, shortShares, boughtCall);

        List<CSVRecord> rows = parse(writer.transactions(TaxTransaction.of(trades, OptionOutcomes.infer(trades)), reportAccounts));

        assertThat(rows).extracting(row -> row.get("transaction_id"), row -> row.get("date"), row -> row.get("action"))
                .containsExactly(
                        tuple(longShares.getId() + "-open", "2025-03-03", "BUY"),
                        tuple(shortShares.getId() + "-open", "2025-03-04", "SELL_SHORT"),
                        tuple(shortShares.getId() + "-close", "2025-03-04", "BUY_TO_COVER"),
                        tuple(boughtCall.getId() + "-open", "2025-03-05", "BUY_TO_OPEN"),
                        tuple(boughtCall.getId() + "-close", "2025-03-06", "SELL_TO_CLOSE"),
                        tuple(longShares.getId() + "-close", "2025-03-10", "SELL")
                );
        assertThat(rows.getFirst().toMap()).isEqualTo(Map.ofEntries(
                Map.entry("transaction_id", longShares.getId() + "-open"),
                Map.entry("trade_id", longShares.getId().toString()),
                Map.entry("date", "2025-03-03"),
                Map.entry("action", "BUY"),
                Map.entry("account_id", ibkr.getId().toString()),
                Map.entry("account_name", "IBKR"),
                Map.entry("account_tax_free", "false"),
                Map.entry("symbol", "AAPL"),
                Map.entry("asset_type", "STOCK"),
                Map.entry("option_type", ""),
                Map.entry("strike_price", ""),
                Map.entry("expiry_date", ""),
                Map.entry("currency", "USD"),
                Map.entry("quantity", "10"),
                Map.entry("price", "150.25"),
                Map.entry("multiplier", "1"),
                Map.entry("gross_amount", "1502.50"),
                Map.entry("fees", "0.00"),
                Map.entry("related_trade_id", "")
        ));
        assertThat(rows.getLast().get("fees")).isEqualTo("1.00");
        assertThat(rows.get(2).get("gross_amount")).isEqualTo("145.00");
        CSVRecord callClose = rows.get(4);
        assertThat(callClose.get("multiplier")).isEqualTo("100");
        assertThat(callClose.get("gross_amount")).isEqualTo("420.00");
        assertThat(callClose.get("account_tax_free")).isEqualTo("true");
    }

    @Test
    void transactionsMarkExpiriesAndAssignmentsOnTheirOwnRows() {
        LocalDate expiry = LocalDate.of(2025, 2, 21);
        Trade shares = trade("AAPL").account(ibkr).quantity("100").prices("50.00", "55.00")
                .heldBetween(LocalDate.of(2025, 1, 2), expiry).build();
        Trade assignedCall = trade("AAPL").account(ibkr).option(OptionType.CALL, "55", expiry)
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0").heldBetween(LocalDate.of(2025, 1, 3), expiry)
                .build();
        Trade expiredPut = trade("AAPL").account(ibkr).option(OptionType.PUT, "45", expiry)
                .direction(TradeDirection.SHORT).quantity("1").prices("1.00", "0").heldBetween(LocalDate.of(2025, 1, 3), expiry)
                .build();
        List<Trade> trades = List.of(shares, assignedCall, expiredPut);

        List<CSVRecord> rows = parse(writer.transactions(TaxTransaction.of(trades, OptionOutcomes.infer(trades)), reportAccounts));

        assertThat(rows)
                .filteredOn(row -> row.get("date").equals("2025-02-21"))
                .extracting(row -> row.get("trade_id"), row -> row.get("action"), row -> row.get("related_trade_id"))
                .containsExactlyInAnyOrder(
                        tuple(shares.getId().toString(), "SELL", ""),
                        tuple(assignedCall.getId().toString(), "ASSIGNED", shares.getId().toString()),
                        tuple(expiredPut.getId().toString(), "EXPIRED", "")
                );
    }

    @Test
    void textCellsAreNeutralizedAgainstFormulaInjection() {
        Account formulaAccount = account("@SUM(A1:A9)", false);
        ReportAccounts accountsWithFormula = ReportAccounts.of(List.of(formulaAccount));
        Trade injected = trade("=CMD").account(formulaAccount).quantity("5").prices("50.00", "45.00").fees("0.50")
                .notes("+HYPERLINK(\"http://x\")").build();

        CSVRecord ledger = parse(writer.tradeLedger(List.of(injected), accountsWithFormula, true)).getFirst();
        CSVRecord transaction = parse(writer.transactions(
                TaxTransaction.of(List.of(injected), OptionOutcomes.infer(List.of(injected))), accountsWithFormula)).getFirst();

        assertThat(ledger.get("symbol")).isEqualTo("'=CMD");
        assertThat(ledger.get("account_name")).isEqualTo("'@SUM(A1:A9)");
        assertThat(ledger.get("notes")).isEqualTo("'+HYPERLINK(\"http://x\")");
        assertThat(ledger.get("gross_pnl")).isEqualTo("-25.00");
        assertThat(ledger.get("recorded_realized_pnl")).isEqualTo("-25.50");
        assertThat(transaction.get("symbol")).isEqualTo("'=CMD");
        assertThat(transaction.get("account_name")).isEqualTo("'@SUM(A1:A9)");
    }

    @Test
    void decimalsNeverUseExponentNotation() {
        Trade trade = trade("AAPL").option(OptionType.CALL, "1.5E+2", LocalDate.of(2025, 3, 21)).build();
        trade.setQuantity(new BigDecimal("1E+3"));
        trade.setEntryPrice(new BigDecimal("1E+1"));
        trade.setExitPrice(new BigDecimal("2E+1"));
        trade.setFees(new BigDecimal("1E+1"));
        trade.setRealizedPnl(new BigDecimal("1E+6"));

        CSVRecord ledger = parse(writer.tradeLedger(List.of(trade), reportAccounts, false)).getFirst();
        List<CSVRecord> transactions = parse(writer.transactions(
                TaxTransaction.of(List.of(trade), OptionOutcomes.infer(List.of(trade))), reportAccounts));

        assertThat(ledger.get("quantity")).isEqualTo("1000");
        assertThat(ledger.get("strike_price")).isEqualTo("150");
        assertThat(ledger.get("entry_price")).isEqualTo("10");
        assertThat(ledger.get("fees")).isEqualTo("10.00");
        assertThat(ledger.get("gross_pnl")).isEqualTo("1000000.00");
        assertThat(ledger.get("recorded_realized_pnl")).isEqualTo("1000000.00");
        assertThat(transactions.getLast().get("gross_amount")).isEqualTo("2000000.00");
        assertThat(transactions.getLast().get("multiplier")).isEqualTo("100");
        assertThat(String.join(",", ledger.values()) + String.join(",", transactions.getLast().values())).doesNotContain("E+");
    }

    private static List<CSVRecord> parse(String csv) {
        CSVFormat headerFirst = CSVFormat.DEFAULT.builder().setHeader().get();
        try (CSVParser parser = CSVParser.parse(csv, headerFirst)) {
            return parser.getRecords();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
