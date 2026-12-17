package com.transactionapi.constants;

import com.transactionapi.model.Trade;

/** What a closed trade traded, in report order: stock, then calls, then puts. */
public enum TaxReportInstrument {
    STOCK("Stocks", "Stock"),
    OPTION_CALL("Calls", "Call"),
    OPTION_PUT("Puts", "Put");

    private final String pluralLabel;
    private final String singularLabel;

    TaxReportInstrument(String pluralLabel, String singularLabel) {
        this.pluralLabel = pluralLabel;
        this.singularLabel = singularLabel;
    }

    public static TaxReportInstrument of(Trade trade) {
        if (trade.getAssetType() == AssetType.STOCK) {
            return STOCK;
        }
        return switch (trade.getOptionType()) {
            case CALL -> OPTION_CALL;
            case PUT -> OPTION_PUT;
        };
    }

    public String pluralLabel() {
        return pluralLabel;
    }

    public String singularLabel() {
        return singularLabel;
    }
}
