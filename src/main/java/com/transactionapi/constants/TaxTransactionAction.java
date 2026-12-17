package com.transactionapi.constants;

/** One side of a recorded round trip, as the raw transactions export lists it. */
public enum TaxTransactionAction {
    BUY,
    SELL,
    SELL_SHORT,
    BUY_TO_COVER,
    BUY_TO_OPEN,
    SELL_TO_CLOSE,
    SELL_TO_OPEN,
    BUY_TO_CLOSE,
    /** An option closed at a price of zero that no same-day share trade explains. */
    EXPIRED,
    /** A written option settled by shares changing hands at the strike, inferred from the share trade. */
    ASSIGNED
}
