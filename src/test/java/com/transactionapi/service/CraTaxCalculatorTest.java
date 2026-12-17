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
import com.transactionapi.service.CraTaxReport.CostLedgerRow;
import com.transactionapi.service.CraTaxReport.Disposition;
import com.transactionapi.service.CraTaxReport.LedgerEntry;
import com.transactionapi.service.CraTaxReport.OptionPremium;
import com.transactionapi.service.CraTaxReport.PremiumOutcome;
import com.transactionapi.service.CraTaxReport.YearTotal;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class CraTaxCalculatorTest {

    private final Account margin = account("Margin", false);
    private final Account tfsa = account("TFSA", true);
    private final ReportAccounts accounts = ReportAccounts.of(List.of(margin, tfsa));

    @Test
    void pooledAverageCostSplitsGainsDifferentlyFromLotsButMatchesTheirTotal() {
        Trade first = cad("AAPL").account(margin).quantity("100").prices("10.00", "12.00")
                .heldBetween(day(2025, 1, 2), day(2025, 3, 3)).build();
        Trade second = cad("AAPL").account(margin).quantity("100").prices("14.00", "13.00")
                .heldBetween(day(2025, 2, 3), day(2025, 4, 1)).build();

        CraTaxReport report = compute(2025, first, second);

        // Average cost after both buys is 12.00, so the first sale breaks even and the second gains 100.
        assertThat(report.dispositions())
                .extracting(Disposition::tradeId, d -> d.proceedsCad().toPlainString(), d -> d.costCad().toPlainString(),
                        d -> d.gainLossCad().toPlainString())
                .containsExactly(
                        tuple(first.getId(), "1200.00", "1200.00", "0.00"),
                        tuple(second.getId(), "1300.00", "1200.00", "100.00")
                );
        assertThat(report.lotView()).extracting(lot -> lot.gainLossCad().toPlainString())
                .containsExactly("200.00", "-100.00");
        YearTotal total = report.yearTotals().getFirst();
        assertThat(total.netCapitalGainCad()).isEqualByComparingTo("100.00");
        assertThat(total.lotViewNetCad()).isEqualByComparingTo("100.00");
        assertThat(report.costLedger())
                .extracting(CostLedgerRow::entry, row -> row.sharesHeld().toPlainString(), row -> row.totalCostCad().toPlainString())
                .containsExactly(
                        tuple(LedgerEntry.BUY, "100", "1000.00"),
                        tuple(LedgerEntry.BUY, "200", "2400.00"),
                        tuple(LedgerEntry.SELL, "100", "1200.00"),
                        tuple(LedgerEntry.SELL, "0", "0.00")
                );
    }

    @Test
    void usdAmountsConvertAtEachTransactionDatesRate() {
        Trade usd = trade("MSFT").account(margin).quantity("10").prices("100.00", "110.00")
                .heldBetween(day(2025, 3, 3), day(2025, 3, 10)).build();
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        rates.put(day(2025, 3, 3), new BigDecimal("1.3000"));
        // Saturday the 8th and Sunday the 9th are absent; the 10th has its own rate.
        rates.put(day(2025, 3, 7), new BigDecimal("1.3500"));
        rates.put(day(2025, 3, 10), new BigDecimal("1.4000"));

        CraTaxReport report = CraTaxCalculator.compute(
                2025, List.of(usd), accounts, OptionOutcomes.infer(List.of(usd)), new UsdCadRates.RateTable(rates, day(2026, 12, 17)));

        Disposition sale = report.dispositions().getFirst();
        assertThat(sale.proceedsCad()).isEqualByComparingTo("1540.00");
        assertThat(sale.costCad()).isEqualByComparingTo("1300.00");
        assertThat(sale.gainLossCad()).isEqualByComparingTo("240.00");
        assertThat(report.usesProvisionalRates()).isFalse();
    }

    @Test
    void aDayTradeLossRepurchasedAndHeldIsFullyDeniedAndAddedToTheNewShares() {
        Trade dayTrade = cad("SHOP").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2025, 1, 10), day(2025, 1, 10)).build();
        Trade repurchase = cad("SHOP").account(margin).quantity("100").prices("8.00", "9.00")
                .heldBetween(day(2025, 1, 15), day(2025, 3, 31)).build();

        CraTaxReport report = compute(2025, dayTrade, repurchase);

        // Every losing sale is checked: the day trade is superficial, the later sale of the repurchase is not.
        assertThat(report.superficialLosses()).hasSize(2);
        assertThat(report.superficialLosses().getFirst()).satisfies(loss -> {
            assertThat(loss.lossCad()).isEqualByComparingTo("200.00");
            assertThat(loss.sharesBoughtInWindow()).isEqualByComparingTo("200");
            assertThat(loss.sharesHeldAfterWindow()).isEqualByComparingTo("100");
            assertThat(loss.deniedCad()).isEqualByComparingTo("200.00");
            assertThat(loss.addedTo()).isEqualTo("Added 200.00 to the cost of the SHOP shares bought 2025-01-15");
        });
        assertThat(report.superficialLosses().getLast().addedTo()).isEqualTo("Not superficial");
        // The repurchased shares cost 800 + 200 denied, so selling them at 900 loses 100.
        assertThat(report.dispositions())
                .extracting(d -> d.gainLossCad().toPlainString(), d -> d.superficialLossDeniedCad().toPlainString(),
                        d -> d.allowableGainLossCad().toPlainString())
                .containsExactly(tuple("-200.00", "200.00", "0.00"), tuple("-100.00", "0.00", "-100.00"));
        assertThat(report.costLedger()).extracting(CostLedgerRow::entry).containsExactly(
                LedgerEntry.BUY, LedgerEntry.SELL, LedgerEntry.BUY, LedgerEntry.SUPERFICIAL_LOSS_ADDED, LedgerEntry.SELL);
        YearTotal total = report.yearTotals().getFirst();
        assertThat(total.superficialLossDeniedCad()).isEqualByComparingTo("200.00");
        assertThat(total.netCapitalGainCad()).isEqualByComparingTo("-100.00");
        assertThat(total.lotViewNetCad()).isEqualByComparingTo("-100.00");
    }

    @Test
    void aRepurchaseInATaxFreeAccountDeniesTheLossWithoutAddingItToCost() {
        Trade loss = cad("SHOP").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2025, 1, 2), day(2025, 2, 3)).build();
        Trade tfsaBuy = cad("SHOP").account(tfsa).quantity("50").prices("8.00", "9.00")
                .heldBetween(day(2025, 2, 10), day(2025, 6, 30)).build();

        CraTaxReport report = compute(2025, loss, tfsaBuy);

        assertThat(report.superficialLosses()).singleElement().satisfies(check -> {
            assertThat(check.deniedCad()).isEqualByComparingTo("100.00");
            assertThat(check.addedTo()).isEqualTo("Lost: the substitute shares are in a tax-free account");
        });
        assertThat(report.dispositions()).singleElement()
                .satisfies(sale -> assertThat(sale.allowableGainLossCad()).isEqualByComparingTo("-100.00"));
        assertThat(report.lotView()).extracting(lot -> lot.taxFree()).containsExactly(false, true);
    }

    @Test
    void aLossWithoutARepurchaseHeldAfterThirtyDaysStands() {
        Trade loss = cad("SHOP").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2025, 1, 2), day(2025, 2, 3)).build();
        Trade quickRebuy = cad("SHOP").account(margin).quantity("100").prices("8.00", "8.50")
                .heldBetween(day(2025, 2, 10), day(2025, 2, 20)).build();

        CraTaxReport report = compute(2025, loss, quickRebuy);

        assertThat(report.superficialLosses()).singleElement().satisfies(check -> {
            assertThat(check.sharesHeldAfterWindow()).isEqualByComparingTo("0");
            assertThat(check.deniedCad()).isEqualByComparingTo("0.00");
            assertThat(check.addedTo()).isEqualTo("Not superficial");
        });
    }

    @Test
    void anAssignedCoveredCallAddsItsPremiumToTheShareSale() {
        Trade shares = cad("AAPL").account(margin).quantity("100").prices("50.00", "55.00")
                .heldBetween(day(2025, 1, 2), day(2025, 2, 21)).build();
        Trade call = cad("AAPL").account(margin).option(OptionType.CALL, "55", day(2025, 2, 21))
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0").fees("1.00")
                .heldBetween(day(2025, 1, 3), day(2025, 2, 21)).build();

        CraTaxReport report = compute(2025, shares, call);

        assertThat(report.dispositions()).singleElement().satisfies(sale -> {
            assertThat(sale.tradeId()).isEqualTo(shares.getId());
            assertThat(sale.proceedsCad()).isEqualByComparingTo("5700.00");
            assertThat(sale.outlaysCad()).isEqualByComparingTo("1.00");
            assertThat(sale.gainLossCad()).isEqualByComparingTo("699.00");
        });
        assertThat(report.optionPremiums()).singleElement().satisfies(premium -> {
            assertThat(premium.outcome()).isEqualTo(PremiumOutcome.ASSIGNED);
            assertThat(premium.netCad()).isEqualByComparingTo("0.00");
            assertThat(premium.note()).isEqualTo("Premium added to the proceeds of the AAPL shares sold 2025-02-21");
        });
        assertThat(report.yearTotals().getFirst().lotViewNetCad()).isEqualByComparingTo("699.00");
    }

    @Test
    void anAssignedPutTakesItsPremiumOffTheSharesCost() {
        Trade put = cad("AAPL").account(margin).option(OptionType.PUT, "50", day(2025, 3, 21))
                .direction(TradeDirection.SHORT).quantity("1").prices("1.50", "0")
                .heldBetween(day(2025, 3, 3), day(2025, 3, 21)).build();
        Trade shares = cad("AAPL").account(margin).quantity("100").prices("50.00", "51.00")
                .heldBetween(day(2025, 3, 21), day(2025, 4, 30)).build();

        CraTaxReport report = compute(2025, put, shares);

        assertThat(report.dispositions()).singleElement().satisfies(sale -> {
            assertThat(sale.costCad()).isEqualByComparingTo("4850.00");
            assertThat(sale.gainLossCad()).isEqualByComparingTo("250.00");
        });
        assertThat(report.optionPremiums()).singleElement()
                .satisfies(premium -> assertThat(premium.outcome()).isEqualTo(PremiumOutcome.ASSIGNED));
    }

    @Test
    void writtenOptionsAreRecognizedNetAtClose() {
        Trade expired = cad("AAPL").account(margin).option(OptionType.CALL, "60", day(2025, 2, 21))
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0").fees("1.00")
                .heldBetween(day(2025, 1, 3), day(2025, 2, 21)).build();
        Trade boughtBack = cad("AAPL").account(margin).option(OptionType.CALL, "60", day(2025, 3, 21))
                .direction(TradeDirection.SHORT).quantity("2").prices("2.00", "1.00")
                .heldBetween(day(2025, 2, 24), day(2025, 3, 3)).build();
        Trade writtenLastYear = cad("AAPL").account(margin).option(OptionType.PUT, "40", day(2025, 1, 17))
                .direction(TradeDirection.SHORT).quantity("1").prices("1.00", "0")
                .heldBetween(day(2024, 12, 16), day(2025, 1, 17)).build();

        CraTaxReport report = compute(2025, expired, boughtBack, writtenLastYear);

        assertThat(report.optionPremiums())
                .extracting(OptionPremium::tradeId, OptionPremium::outcome, p -> p.netCad().toPlainString(),
                        OptionPremium::writtenInEarlierYear)
                .containsExactly(
                        tuple(writtenLastYear.getId(), PremiumOutcome.EXPIRED, "100.00", true),
                        tuple(expired.getId(), PremiumOutcome.EXPIRED, "199.00", false),
                        tuple(boughtBack.getId(), PremiumOutcome.BOUGHT_BACK, "200.00", false)
                );
        assertThat(report.dispositions())
                .extracting(Disposition::description)
                .contains("1 AAPL 2025-02-21 60 CALL expired");
        assertThat(report.yearTotals().getFirst().optionPremiumNetCad()).isEqualByComparingTo("499.00");
    }

    @Test
    void aZeroPriceCallIsExpiredWhenNoSameAccountShareSaleSettlesIt() {
        Trade call = cad("AAPL").account(margin).option(OptionType.CALL, "55", day(2025, 2, 21))
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0")
                .heldBetween(day(2025, 1, 3), day(2025, 2, 21)).build();
        Trade saleInOtherAccount = cad("AAPL").account(tfsa).quantity("100").prices("50.00", "55.00")
                .heldBetween(day(2025, 1, 2), day(2025, 2, 21)).build();
        Trade saleAtOtherPrice = cad("AAPL").quantity("100").prices("50.00", "54.00")
                .heldBetween(day(2025, 1, 2), day(2025, 2, 21)).build();

        OptionOutcomes outcomes = OptionOutcomes.infer(List.of(call, saleInOtherAccount, saleAtOtherPrice));

        assertThat(outcomes.of(call).kind()).isEqualTo(OptionOutcomes.Kind.EXPIRED);
    }

    @Test
    void marginInterestIsPerYearInCadAtTheYearsAverageRate() {
        // 1000 USD notional at 36.5% accrues 1.00 USD a day: 10 days in 2024 and 10 in 2025.
        Trade marginTrade = trade("MSFT").account(margin).quantity("10").prices("100.00", "110.00").marginRate("36.50")
                .heldBetween(day(2024, 12, 22), day(2025, 1, 11)).build();
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        rates.put(day(2024, 12, 20), new BigDecimal("1.4000"));
        rates.put(day(2025, 1, 2), new BigDecimal("1.3000"));
        rates.put(day(2025, 1, 10), new BigDecimal("1.3000"));
        rates.put(day(2025, 12, 31), new BigDecimal("1.4000"));

        CraTaxReport report = CraTaxCalculator.compute(
                2025, List.of(marginTrade), accounts, OptionOutcomes.infer(List.of(marginTrade)), new UsdCadRates.RateTable(rates, day(2026, 12, 17)));

        assertThat(report.marginInterest()).singleElement().satisfies(row -> {
            assertThat(row.year()).isEqualTo(2025);
            assertThat(row.interest()).isEqualByComparingTo("10.00");
            assertThat(row.cadPerUnit()).isEqualByComparingTo("1.3333");
            assertThat(row.interestCad()).isEqualByComparingTo("13.33");
        });
        assertThat(report.yearTotals().getFirst().marginInterestCad()).isEqualByComparingTo("13.33");
    }

    @Test
    void aSingleYearStartsTheCostLedgerWithTheSharesCarriedIn() {
        Trade carried = cad("AAPL").account(margin).quantity("100").prices("10.00", "12.00")
                .heldBetween(day(2024, 6, 3), day(2025, 3, 3)).build();
        Trade closedLastYear = cad("AAPL").account(margin).quantity("10").prices("9.00", "9.50")
                .heldBetween(day(2024, 6, 3), day(2024, 7, 2)).build();

        CraTaxReport report = compute(2025, carried, closedLastYear);

        assertThat(report.costLedger())
                .extracting(CostLedgerRow::entry, CostLedgerRow::date, row -> row.sharesHeld().toPlainString())
                .containsExactly(
                        tuple(LedgerEntry.OPENING_BALANCE, day(2025, 1, 1), "100"),
                        tuple(LedgerEntry.SELL, day(2025, 3, 3), "0")
                );
        assertThat(report.dispositions()).singleElement()
                .satisfies(sale -> assertThat(sale.tradeId()).isEqualTo(carried.getId()));
    }

    @Test
    void shortSalesAreTheirOwnDispositions() {
        Trade shortSale = cad("QQQ").account(margin).direction(TradeDirection.SHORT).quantity("10").prices("300.00", "290.00")
                .fees("2.00").heldBetween(day(2025, 4, 1), day(2025, 4, 8)).build();

        CraTaxReport report = compute(2025, shortSale);

        assertThat(report.dispositions()).singleElement().satisfies(cover -> {
            assertThat(cover.kind()).isEqualTo(CraTaxReport.DispositionKind.SHORT_SALE);
            assertThat(cover.proceedsCad()).isEqualByComparingTo("3000.00");
            assertThat(cover.costCad()).isEqualByComparingTo("2900.00");
            assertThat(cover.gainLossCad()).isEqualByComparingTo("98.00");
        });
    }

    @Test
    void aDenialForALaterRepurchaseWaitsForItInsteadOfRaisingTheCostOfSharesSoldBefore() {
        // 200 long-held shares at 10; 100 sold at 8 on Dec 10, 100 at 15 on Dec 11; 100 bought back in January.
        Trade lossSale = cad("AAPL").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2024, 6, 3), day(2025, 12, 10)).build();
        Trade gainSale = cad("AAPL").account(margin).quantity("100").prices("10.00", "15.00")
                .heldBetween(day(2024, 6, 3), day(2025, 12, 11)).build();
        Trade january = cad("AAPL").account(margin).quantity("100").prices("9.00", "9.50")
                .heldBetween(day(2026, 1, 5), day(2026, 3, 31)).build();

        CraTaxReport year = compute(2025, lossSale, gainSale, january);
        CraTaxReport allYears = compute(null, lossSale, gainSale, january);

        assertThat(year.dispositions())
                .extracting(d -> d.gainLossCad().toPlainString(), d -> d.superficialLossDeniedCad().toPlainString())
                .containsExactly(tuple("-200.00", "200.00"), tuple("500.00", "0.00"));
        assertThat(year.superficialLosses().getFirst().addedTo())
                .isEqualTo("Added 200.00 to the cost of the AAPL shares bought 2026-01-05");
        // The January shares cost 900 + 200 denied, so selling them at 950 loses 150.
        assertThat(allYears.dispositions()).last()
                .satisfies(sale -> assertThat(sale.gainLossCad()).isEqualByComparingTo("-150.00"));
    }

    @Test
    void aTaxFreeReplacementTakesTheWholeDenialEvenWithOldTaxableSharesHeld() {
        Trade stillHeld = cad("SHOP").account(margin).quantity("100").prices("10.00", "12.00")
                .heldBetween(day(2024, 6, 3), day(2025, 9, 30)).build();
        Trade loss = cad("SHOP").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2024, 6, 3), day(2025, 3, 3)).build();
        Trade tfsaReplacement = cad("SHOP").account(tfsa).quantity("100").prices("8.00", "9.00")
                .heldBetween(day(2025, 3, 10), day(2025, 9, 30)).build();

        CraTaxReport report = compute(2025, stillHeld, loss, tfsaReplacement);

        assertThat(report.superficialLosses().getFirst()).satisfies(check -> {
            assertThat(check.deniedCad()).isEqualByComparingTo("200.00");
            assertThat(check.addedTo()).isEqualTo("Lost: the substitute shares are in a tax-free account");
        });
        // Nothing was added to the taxable pool, so the held shares keep their 1000 cost.
        assertThat(report.dispositions()).last()
                .satisfies(sale -> assertThat(sale.costCad()).isEqualByComparingTo("1000.00"));
    }

    @Test
    void sharesBoughtBeforeTheLossInTheWindowTakeTheDenialAtTheSale() {
        Trade loss = cad("SHOP").account(margin).quantity("100").prices("10.00", "8.00")
                .heldBetween(day(2024, 6, 3), day(2025, 3, 20)).build();
        Trade boughtFirst = cad("SHOP").account(margin).quantity("100").prices("9.00", "9.50")
                .heldBetween(day(2025, 3, 3), day(2025, 9, 30)).build();

        CraTaxReport report = compute(2025, loss, boughtFirst);

        // Pooled cost at the sale is (1000 + 900) / 200 = 9.50 a share, so the loss is 150; the pool then
        // holds the March shares at 950 + 150 denied.
        assertThat(report.superficialLosses().getFirst().addedTo())
                .isEqualTo("Added 150.00 to the cost of the SHOP shares held 2025-03-20");
        assertThat(report.dispositions()).last()
                .satisfies(sale -> assertThat(sale.costCad()).isEqualByComparingTo("1100.00"));
    }

    @Test
    void anOldTradeWithoutARateDoesNotBreakAnotherYear() {
        Trade usdOption2015 = trade("AAPL").account(margin).option(OptionType.CALL, "100", day(2015, 6, 19))
                .direction(TradeDirection.SHORT).quantity("1").prices("2.00", "0").heldBetween(day(2015, 5, 1), day(2015, 6, 19))
                .build();
        Trade usdShort2015 = trade("QQQ").account(margin).direction(TradeDirection.SHORT).quantity("1")
                .prices("100.00", "90.00").heldBetween(day(2015, 5, 1), day(2015, 5, 8)).build();
        Trade cad2025 = cad("SHOP").account(margin).quantity("10").prices("10.00", "12.00")
                .heldBetween(day(2025, 3, 3), day(2025, 3, 10)).build();

        CraTaxReport report = compute(2025, usdOption2015, usdShort2015, cad2025);

        assertThat(report.dispositions()).singleElement()
                .satisfies(sale -> assertThat(sale.tradeId()).isEqualTo(cad2025.getId()));
    }

    @Test
    void aYearBeforeAnyUsdTradeHasNoRatesAndDoesNotFail() {
        Trade cad2024 = cad("SHOP").account(margin).quantity("10").prices("10.00", "12.00")
                .heldBetween(day(2024, 3, 4), day(2024, 3, 11)).build();
        Trade usd2025 = trade("MSFT").account(margin).quantity("10").prices("100.00", "110.00")
                .heldBetween(day(2025, 3, 3), day(2025, 3, 10)).build();

        CraTaxReport year2024 = compute(2024, cad2024, usd2025);
        CraTaxReport year2025 = compute(2025, cad2024, usd2025);

        assertThat(year2024.ratesUsed()).isEmpty();
        assertThat(year2025.ratesUsed()).containsOnlyKeys(day(2025, 3, 3), day(2025, 3, 10));
    }

    @Test
    void aSingleLotMatchesItsCraDispositionToTheCent() {
        Trade fractionalPrice = trade("XYZ").account(margin).quantity("1").prices("10.004", "10.006")
                .heldBetween(day(2025, 3, 3), day(2025, 3, 10)).build();

        CraTaxReport report = compute(2025, fractionalPrice);

        assertThat(report.lotView().getFirst().costCad()).isEqualByComparingTo(report.dispositions().getFirst().costCad());
        assertThat(report.yearTotals().getFirst().lotViewNetCad())
                .isEqualByComparingTo(report.yearTotals().getFirst().netCapitalGainCad());
    }

    @Test
    void eachSharePurchaseSettlesAtMostItsOwnQuantityOfAssignedPuts() {
        LocalDate expiry = day(2025, 3, 21);
        Trade firstPut = cad("AAPL").account(margin).option(OptionType.PUT, "50", expiry).direction(TradeDirection.SHORT)
                .quantity("1").prices("1.50", "0").heldBetween(day(2025, 3, 3), expiry).build();
        Trade secondPut = cad("AAPL").account(margin).option(OptionType.PUT, "50", expiry).direction(TradeDirection.SHORT)
                .quantity("1").prices("1.00", "0").heldBetween(day(2025, 3, 4), expiry).build();
        Trade hundredShares = cad("AAPL").account(margin).quantity("100").prices("50.00", "51.00")
                .heldBetween(expiry, day(2025, 4, 30)).build();

        OptionOutcomes outcomes = OptionOutcomes.infer(List.of(firstPut, secondPut, hundredShares));

        assertThat(outcomes.of(firstPut).kind()).isEqualTo(OptionOutcomes.Kind.ASSIGNED);
        assertThat(outcomes.of(secondPut).kind()).isEqualTo(OptionOutcomes.Kind.EXPIRED);
    }

    @Test
    void assignmentNeedsTheSameCurrency() {
        LocalDate expiry = day(2025, 2, 21);
        Trade usdCall = trade("AAPL").account(margin).option(OptionType.CALL, "55", expiry).direction(TradeDirection.SHORT)
                .quantity("1").prices("2.00", "0").heldBetween(day(2025, 1, 3), expiry).build();
        Trade cadShares = cad("AAPL").account(margin).quantity("100").prices("50.00", "55.00")
                .heldBetween(day(2025, 1, 2), expiry).build();

        assertThat(OptionOutcomes.infer(List.of(usdCall, cadShares)).of(usdCall).kind())
                .isEqualTo(OptionOutcomes.Kind.EXPIRED);
    }

    @Test
    void aTradeDatedAfterTodayConvertsAtTheLatestPublishedRateProvisionally() {
        // Logged with a future close date: no rate exists for it yet, so it takes today's (Friday's) rate.
        Trade usd = trade("MSFT").account(margin).quantity("10").prices("100.00", "110.00")
                .heldBetween(day(2025, 6, 27), day(2025, 8, 1)).build();
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        rates.put(day(2025, 6, 27), new BigDecimal("1.3000"));

        CraTaxReport report = CraTaxCalculator.compute(
                2025, List.of(usd), accounts, OptionOutcomes.infer(List.of(usd)), new UsdCadRates.RateTable(rates, day(2025, 6, 30)));

        assertThat(report.dispositions().getFirst().proceedsCad()).isEqualByComparingTo("1430.00");
        assertThat(report.ratesUsed()).containsEntry(day(2025, 8, 1), new BigDecimal("1.3000"));
        assertThat(report.ratesAsOf()).isEqualTo(day(2025, 6, 30));
        assertThat(report.usesProvisionalRates()).isTrue();
    }

    private CraTaxReport compute(Integer taxYear, Trade... trades) {
        List<Trade> all = List.of(trades);
        return CraTaxCalculator.compute(taxYear, all, accounts, OptionOutcomes.infer(all), flatUsdRate());
    }

    private static UsdCadRates.RateTable flatUsdRate() {
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        for (LocalDate date = day(2024, 1, 1); date.isBefore(day(2026, 1, 1)); date = date.plusDays(1)) {
            rates.put(date, new BigDecimal("1.3500"));
        }
        return new UsdCadRates.RateTable(rates, day(2026, 12, 17));
    }

    private static ReportFixtures.TradeBuilder cad(String symbol) {
        return trade(symbol).currency(Currency.CAD);
    }

    private static LocalDate day(int year, int month, int dayOfMonth) {
        return LocalDate.of(year, month, dayOfMonth);
    }
}
