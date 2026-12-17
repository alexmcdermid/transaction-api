package com.transactionapi.service;

import static com.transactionapi.service.ReportFixtures.trade;
import static org.assertj.core.api.Assertions.assertThat;

import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.model.Trade;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TradeLotsTest {

    @Test
    void longStockProceedsAreExitValueAndCostIsEntryValue() {
        Trade longStock = trade("AAPL").quantity("100").prices("150.25", "155.75").fees("1.00").build();

        TradeLots.Lot lot = TradeLots.lot(longStock);

        assertThat(TradeLots.description(longStock)).isEqualTo("100 AAPL");
        assertThat(lot.proceeds()).isEqualTo("15575.00");
        assertThat(lot.cost()).isEqualTo("15025.00");
        assertThat(lot.outlays()).isEqualTo("1.00");
        assertThat(lot.gainLoss()).isEqualTo("549.00");
    }

    @Test
    void shortStockProceedsAreEntryValueAndCostIsExitValue() {
        Trade shortStock = trade("TSLA").direction(TradeDirection.SHORT).quantity("50").prices("200.00", "210.00")
                .fees("0.50").build();

        TradeLots.Lot lot = TradeLots.lot(shortStock);

        assertThat(lot.proceeds()).isEqualTo("10000.00");
        assertThat(lot.cost()).isEqualTo("10500.00");
        assertThat(lot.outlays()).isEqualTo("0.50");
        assertThat(lot.gainLoss()).isEqualTo("-500.50");
    }

    @Test
    void optionsApplyTheContractMultiplierAndShortsCollectThePremium() {
        Trade longCall = trade("AAPL").option(OptionType.CALL, "150.0000", LocalDate.of(2025, 3, 21))
                .quantity("2").prices("1.25", "2.10").fees("1.30").build();
        Trade shortPut = trade("SPY").option(OptionType.PUT, "512.5000", LocalDate.of(2025, 6, 20))
                .direction(TradeDirection.SHORT).quantity("3").prices("4.20", "1.05").fees("1.95").build();

        assertThat(TradeLots.description(longCall)).isEqualTo("2 AAPL 2025-03-21 150 CALL");
        assertThat(TradeLots.lot(longCall)).isEqualTo(new TradeLots.Lot(
                new java.math.BigDecimal("420.00"), new java.math.BigDecimal("250.00"),
                new java.math.BigDecimal("1.30"), new java.math.BigDecimal("168.70")));
        assertThat(TradeLots.description(shortPut)).isEqualTo("3 SPY 2025-06-20 512.5 PUT");
        assertThat(TradeLots.lot(shortPut).proceeds()).isEqualTo("1260.00");
        assertThat(TradeLots.lot(shortPut).cost()).isEqualTo("315.00");
        assertThat(TradeLots.lot(shortPut).gainLoss()).isEqualTo("943.05");
    }

    @Test
    void outlaysAreTheRecordedFeesWithoutEstimatedMarginInterest() {
        Trade marginLong = trade("AAPL").quantity("100").prices("150.00", "160.00").fees("2.00").marginRate("7.30")
                .heldBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 2, 20)).build();

        TradeLots.Lot lot = TradeLots.lot(marginLong);

        // 15000 notional * 7.3% * 50/365 = 150.00 of margin interest is in recorded P/L, not in the lot.
        assertThat(marginLong.getRealizedPnl()).isEqualTo("848.00");
        assertThat(lot.outlays()).isEqualTo("2.00");
        assertThat(lot.gainLoss()).isEqualTo("998.00");
    }

    @Test
    void fractionalQuantitiesRoundHalfUpAndStillFoot() {
        Trade halfShare = trade("BTC").quantity("0.5000000000").prices("10.00", "10.01").build();
        Trade thirdShare = trade("XYZ").quantity("0.3").prices("1.115", "1.125").build();

        TradeLots.Lot half = TradeLots.lot(halfShare);
        TradeLots.Lot third = TradeLots.lot(thirdShare);

        assertThat(TradeLots.description(halfShare)).isEqualTo("0.5 BTC");
        assertThat(half.proceeds()).isEqualTo("5.01");
        assertThat(half.cost()).isEqualTo("5.00");
        assertThat(half.gainLoss()).isEqualTo("0.01");
        assertThat(third.proceeds()).isEqualTo("0.34");
        assertThat(third.cost()).isEqualTo("0.33");
        // Rounding proceeds and cost separately puts gain/loss 0.01 off the recorded 0.00.
        assertThat(thirdShare.getRealizedPnl()).isEqualTo("0.00");
        assertThat(third.gainLoss()).isEqualTo("0.01");
    }

    @Test
    void everyLotFootsExactly() {
        List<Trade> trades = new ArrayList<>();
        for (TradeDirection direction : TradeDirection.values()) {
            for (String quantity : List.of("1", "0.3333", "7", "12.5")) {
                for (String fees : List.of("0", "0.99", "4.95")) {
                    trades.add(trade("AAPL").direction(direction).quantity(quantity).prices("10.0137", "9.4471")
                            .fees(fees).build());
                    trades.add(trade("AAPL").option(OptionType.CALL, "12.5", LocalDate.of(2025, 4, 17))
                            .direction(direction).quantity(quantity).prices("0.37", "1.0450").fees(fees).build());
                }
            }
        }

        assertThat(trades).allSatisfy(trade -> {
            TradeLots.Lot lot = TradeLots.lot(trade);
            assertThat(lot.proceeds().subtract(lot.cost()).subtract(lot.outlays())).isEqualTo(lot.gainLoss());
        });
    }
}
