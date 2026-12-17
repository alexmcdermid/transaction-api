package com.transactionapi.service;

import com.transactionapi.model.Trade;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.stereotype.Service;

/**
 * Writes the raw CSV exports: trades and transactions as recorded, with nothing computed beyond each row's
 * own arithmetic. Computed reports are the workbook and the PDF. Text cells are guarded against spreadsheet
 * formula injection; numbers are plain decimals, dates ISO {@code yyyy-MM-dd} and instants ISO-8601 UTC.
 */
@Service
public class TaxReportCsvWriter {

    private static final List<String> TRADE_LEDGER_HEADER = List.of(
            "trade_id", "account_id", "account_name", "account_tax_free", "symbol", "asset_type", "option_type",
            "strike_price", "expiry_date", "currency", "direction", "quantity", "entry_price", "exit_price", "fees",
            "margin_rate", "margin_interest", "opened_at", "closed_at", "gross_pnl", "recorded_realized_pnl", "notes",
            "created_at", "updated_at"
    );
    private static final List<String> TRANSACTIONS_HEADER = List.of(
            "transaction_id", "trade_id", "date", "action", "account_id", "account_name", "account_tax_free",
            "symbol", "asset_type", "option_type", "strike_price", "expiry_date", "currency", "quantity", "price",
            "multiplier", "gross_amount", "fees", "related_trade_id"
    );

    /**
     * Every filtered closed trade as recorded. Notes stay blank unless {@code includeNotes}. Gross P/L is
     * exact, so it reconciles with recorded realized P/L.
     */
    String tradeLedger(List<Trade> trades, ReportAccounts accounts, boolean includeNotes) {
        List<List<String>> records = trades.stream()
                .map(trade -> List.of(
                        trade.getId().toString(),
                        uuid(trade.getAccountId()),
                        text(accounts.name(trade.getAccountId())),
                        String.valueOf(accounts.isTaxFree(trade.getAccountId())),
                        text(trade.getSymbol()),
                        trade.getAssetType().name(),
                        trade.getOptionType() != null ? trade.getOptionType().name() : "",
                        plain(trade.getStrikePrice()),
                        date(trade.getExpiryDate()),
                        trade.getCurrency().name(),
                        trade.getDirection().name(),
                        plain(trade.getQuantity()),
                        plain(trade.getEntryPrice()),
                        plain(trade.getExitPrice()),
                        money(trade.getFees()),
                        plain(trade.getMarginRate()),
                        money(TradeCalculations.marginInterest(trade)),
                        date(trade.getOpenedAt()),
                        date(trade.getClosedAt()),
                        exactMoney(TradeCalculations.grossPnl(trade)),
                        money(trade.getRealizedPnl()),
                        includeNotes ? text(trade.getNotes()) : "",
                        instant(trade.getCreatedAt()),
                        instant(trade.getUpdatedAt())
                ))
                .toList();
        return write(TRADE_LEDGER_HEADER, records);
    }

    /**
     * Both sides of every round trip in date order. The round trip's one recorded fee sits on its closing row.
     * {@code related_trade_id} links an assigned option to the share trade it settled into.
     */
    String transactions(List<TaxTransaction> transactions, ReportAccounts accounts) {
        List<List<String>> records = transactions.stream()
                .map(transaction -> {
                    Trade trade = transaction.trade();
                    return List.of(
                            transaction.transactionId(),
                            trade.getId().toString(),
                            date(transaction.date()),
                            transaction.action().name(),
                            uuid(trade.getAccountId()),
                            text(accounts.name(trade.getAccountId())),
                            String.valueOf(accounts.isTaxFree(trade.getAccountId())),
                            text(trade.getSymbol()),
                            trade.getAssetType().name(),
                            trade.getOptionType() != null ? trade.getOptionType().name() : "",
                            plain(trade.getStrikePrice()),
                            date(trade.getExpiryDate()),
                            trade.getCurrency().name(),
                            plain(trade.getQuantity()),
                            plain(transaction.price()),
                            plain(TradeCalculations.multiplier(trade.getAssetType())),
                            exactMoney(transaction.grossAmount()),
                            money(transaction.fees()),
                            uuid(transaction.relatedTradeId())
                    );
                })
                .toList();
        return write(TRANSACTIONS_HEADER, records);
    }

    /** Prefixes {@code '} to text a spreadsheet would otherwise evaluate as a formula. */
    static String text(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return switch (value.charAt(0)) {
            case '=', '+', '-', '@', '\t', '\r', '\n' -> "'" + value;
            default -> value;
        };
    }

    private static String write(List<String> header, List<List<String>> records) {
        StringBuilder csv = new StringBuilder();
        try (CSVPrinter printer = CSVFormat.DEFAULT.print(csv)) {
            printer.printRecord(header);
            printer.printRecords(records);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write CSV export", ex);
        }
        return csv.toString();
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * Exact, with at least 2 decimals: {@code 0.005} stays, {@code 50} becomes {@code 50.00}. Gross P/L is not
     * rounded on its own, so recorded realized P/L is always {@code gross - fees - margin interest} rounded
     * half-up to cents, as TradeService computes it.
     */
    private static String exactMoney(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return (stripped.scale() < 2 ? stripped.setScale(2) : stripped).toPlainString();
    }

    /** Non-money decimals keep their value but drop storage padding, e.g. quantity 100.0000000000 -> 100. */
    private static String plain(BigDecimal value) {
        return value != null ? value.stripTrailingZeros().toPlainString() : "";
    }

    private static String date(LocalDate value) {
        return value != null ? value.toString() : "";
    }

    private static String instant(Instant value) {
        return value != null ? value.toString() : "";
    }

    private static String uuid(UUID value) {
        return value != null ? value.toString() : "";
    }

}
