package com.transactionapi.service;

import static com.transactionapi.service.ReportFixtures.account;
import static com.transactionapi.service.ReportFixtures.trade;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TaxReportExportType;
import com.transactionapi.constants.TaxReportInstrument;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.dto.PositionSummaryRow;
import com.transactionapi.dto.SummaryRow;
import com.transactionapi.dto.TaxReportFilters;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.dto.TaxReportSummaryResponse.MarginInterestAccrued;
import com.transactionapi.service.TaxReportService.SelectedFilters;
import com.transactionapi.model.Account;
import com.transactionapi.model.Trade;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TaxReportServiceTest {

    private static final int TAX_YEAR = 2025;

    private final Account ibkr = account("IBKR", false);
    private final Account tfsa = account("Wealthsimple TFSA", true);
    private final Account apex = account("apex", false);
    private final ReportAccounts reportAccounts = ReportAccounts.of(List.of(ibkr, tfsa, apex));

    @Test
    void totalsArePerCurrencyAndNeverMixUsdWithCad() {
        List<Trade> trades = List.of(
                trade("AAPL").realizedPnl("100.00").fees("1.00").build(),
                trade("MSFT").realizedPnl("-40.00").fees("1.00").build(),
                trade("SHOP").currency(Currency.CAD).realizedPnl("50.00").fees("2.00").build()
        );

        TaxReportSummaryResponse summary = summarize(trades);

        assertThat(summary.totals())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::taxFree,
                        SummaryRow::tradeCount, SummaryRow::winningTrades, SummaryRow::losingTrades)
                .containsExactly(
                        tuple("ALL", "All trades", Currency.CAD, null, 1, 1, 0),
                        tuple("ALL", "All trades", Currency.USD, null, 2, 1, 1)
                );
        assertThat(summary.totals())
                .extracting(row -> row.gains().toPlainString(), row -> row.losses().toPlainString(),
                        row -> row.fees().toPlainString(), row -> row.netRealizedPnl().toPlainString())
                .containsExactly(
                        tuple("50.00", "0.00", "2.00", "50.00"),
                        tuple("100.00", "-40.00", "2.00", "60.00")
                );
    }

    @Test
    void breakevenTradesCountButAreNeitherWinningNorLosing() {
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("AAPL").realizedPnl("0.00").build(),
                trade("AAPL").realizedPnl("12.50").build()
        ));

        SummaryRow total = summary.totals().getFirst();
        assertThat(total.tradeCount()).isEqualTo(2);
        assertThat(total.winningTrades()).isEqualTo(1);
        assertThat(total.losingTrades()).isZero();
        assertThat(total.gains()).isEqualByComparingTo("12.50");
        assertThat(total.losses()).isEqualByComparingTo("0.00");
        assertThat(total.netRealizedPnl()).isEqualByComparingTo("12.50");
    }

    @Test
    void sumsGainsLossesFeesMarginInterestAndNetAtTwoDecimals() {
        Trade marginWinner = trade("MSFT").quantity("10").prices("100.00", "110.00").fees("1.00").marginRate("36.50")
                .heldBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 11)).build();
        Trade loser = trade("TSLA").quantity("5").prices("50.00", "45.00").fees("0.50").build();

        SummaryRow total = summarize(List.of(marginWinner, loser)).totals().getFirst();

        assertThat(marginWinner.getRealizedPnl()).isEqualByComparingTo("89.00");
        assertThat(total.gains()).isEqualTo("89.00");
        assertThat(total.losses()).isEqualTo("-25.50");
        assertThat(total.fees()).isEqualTo("1.50");
        assertThat(total.marginInterest()).isEqualTo("10.00");
        assertThat(total.netRealizedPnl()).isEqualTo("63.50");
        assertThat(List.of(total.gains(), total.losses(), total.fees(), total.marginInterest(), total.netRealizedPnl()))
                .allSatisfy(amount -> assertThat(amount.scale()).isEqualTo(2));
    }

    @Test
    void monthsAreChronologicalThenByCurrency() {
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("AAPL").closedOn(LocalDate.of(2025, 12, 30)).realizedPnl("1.00").build(),
                trade("AAPL").closedOn(LocalDate.of(2025, 1, 15)).realizedPnl("2.00").build(),
                trade("SHOP").currency(Currency.CAD).closedOn(LocalDate.of(2025, 3, 3)).realizedPnl("3.00").build(),
                trade("SHOP").currency(Currency.CAD).closedOn(LocalDate.of(2025, 1, 2)).realizedPnl("4.00").build()
        ));

        assertThat(summary.months())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::taxFree)
                .containsExactly(
                        tuple("2025-01", "2025-01", Currency.CAD, null),
                        tuple("2025-01", "2025-01", Currency.USD, null),
                        tuple("2025-03", "2025-03", Currency.CAD, null),
                        tuple("2025-12", "2025-12", Currency.USD, null)
                );
    }

    @Test
    void accountsCarryTaxFreeIncludeUnassignedAndSortByLabelThenCurrency() {
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("AAPL").account(ibkr).realizedPnl("10.00").build(),
                trade("SHOP").account(tfsa).currency(Currency.CAD).realizedPnl("20.00").build(),
                trade("NVDA").realizedPnl("30.00").build(),
                trade("SHOP").account(ibkr).currency(Currency.CAD).realizedPnl("40.00").build(),
                trade("AMD").account(apex).realizedPnl("50.00").build()
        ));

        assertThat(summary.accounts())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::taxFree)
                .containsExactly(
                        tuple(apex.getId().toString(), "apex", Currency.USD, false),
                        tuple(ibkr.getId().toString(), "IBKR", Currency.CAD, false),
                        tuple(ibkr.getId().toString(), "IBKR", Currency.USD, false),
                        tuple("UNASSIGNED", "Unassigned", Currency.USD, false),
                        tuple(tfsa.getId().toString(), "Wealthsimple TFSA", Currency.CAD, true)
                );
    }

    @Test
    void symbolsSortByNetRealizedPnlDescendingThenSymbolThenCurrency() {
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("TSLA").realizedPnl("-50.00").build(),
                trade("MSFT").realizedPnl("100.00").build(),
                trade("AAPL").realizedPnl("100.00").build(),
                trade("AAPL").currency(Currency.CAD).realizedPnl("60.00").build(),
                trade("AAPL").currency(Currency.CAD).realizedPnl("40.00").build()
        ));

        assertThat(summary.symbols())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::tradeCount)
                .containsExactly(
                        tuple("AAPL", "AAPL", Currency.CAD, 2),
                        tuple("AAPL", "AAPL", Currency.USD, 1),
                        tuple("MSFT", "MSFT", Currency.USD, 1),
                        tuple("TSLA", "TSLA", Currency.USD, 1)
                );
        assertThat(summary.symbols()).extracting(SummaryRow::taxFree).containsOnlyNulls();
    }

    @Test
    void assetTypesUseStocksCallsPutsKeysLabelsAndOrder() {
        LocalDate expiry = LocalDate.of(2025, 12, 19);
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("SPY").option(OptionType.PUT, "500", expiry).realizedPnl("1.00").build(),
                trade("SHOP").currency(Currency.CAD).realizedPnl("2.00").build(),
                trade("SPY").option(OptionType.CALL, "600", expiry).realizedPnl("3.00").build(),
                trade("AAPL").realizedPnl("4.00").build()
        ));

        assertThat(summary.assetTypes())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::taxFree)
                .containsExactly(
                        tuple("STOCK", "Stocks", Currency.CAD, null),
                        tuple("STOCK", "Stocks", Currency.USD, null),
                        tuple("OPTION_CALL", "Calls", Currency.USD, null),
                        tuple("OPTION_PUT", "Puts", Currency.USD, null)
                );
    }

    @Test
    void taxTreatmentCountsUnassignedTradesAsTaxable() {
        TaxReportSummaryResponse summary = summarize(List.of(
                trade("SHOP").account(tfsa).realizedPnl("20.00").build(),
                trade("NVDA").realizedPnl("30.00").build(),
                trade("AAPL").account(ibkr).realizedPnl("-10.00").build()
        ));

        assertThat(summary.taxTreatment())
                .extracting(SummaryRow::key, SummaryRow::label, SummaryRow::currency, SummaryRow::taxFree,
                        SummaryRow::tradeCount, row -> row.netRealizedPnl().toPlainString())
                .containsExactly(
                        tuple("TAXABLE", "Taxable accounts", Currency.USD, false, 2, "20.00"),
                        tuple("TAX_FREE", "Tax-free accounts", Currency.USD, true, 1, "20.00")
                );
    }

    @Test
    void reportsTradeCountAndFirstAndLastCloseDates() {
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(TAX_YEAR, List.of(
                trade("AAPL").closedOn(LocalDate.of(2025, 3, 5)).build(),
                trade("AAPL").closedOn(LocalDate.of(2025, 1, 3)).build(),
                trade("AAPL").closedOn(LocalDate.of(2025, 12, 30)).build()
        ), List.of(), reportAccounts, 7);

        assertThat(summary.taxYear()).isEqualTo(TAX_YEAR);
        assertThat(summary.tradeCount()).isEqualTo(3);
        assertThat(summary.firstClosedOn()).isEqualTo(LocalDate.of(2025, 1, 3));
        assertThat(summary.lastClosedOn()).isEqualTo(LocalDate.of(2025, 12, 30));
        assertThat(summary.repurchaseFlagCount()).isEqualTo(7);
    }

    @Test
    void emptyYearHasNoRowsAndNoCloseDates() {
        TaxReportSummaryResponse summary = summarize(List.of());

        assertThat(summary.tradeCount()).isZero();
        assertThat(summary.firstClosedOn()).isNull();
        assertThat(summary.lastClosedOn()).isNull();
        assertThat(summary.repurchaseFlagCount()).isZero();
        assertThat(List.of(summary.totals(), summary.months(), summary.accounts(), summary.symbols(),
                summary.assetTypes(), summary.taxTreatment()))
                .allSatisfy(rows -> assertThat(rows).isEmpty());
    }

    @Test
    void repurchaseWindowIsInclusiveAtThirtyDaysAndExcludesThirtyOne() {
        Trade loss = loss("AAPL").heldBetween(LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 15)).build();
        Trade thirtyOneBefore = trade("AAPL").openedOn(LocalDate.of(2025, 5, 15)).closedOn(LocalDate.of(2025, 5, 20)).build();
        Trade thirtyBefore = trade("AAPL").openedOn(LocalDate.of(2025, 5, 16)).closedOn(LocalDate.of(2025, 5, 20)).build();
        Trade thirtyAfter = trade("AAPL").openedOn(LocalDate.of(2025, 7, 15)).closedOn(LocalDate.of(2025, 7, 20)).build();
        Trade thirtyOneAfter = trade("AAPL").openedOn(LocalDate.of(2025, 7, 16)).closedOn(LocalDate.of(2025, 7, 20)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(loss),
                List.of(loss, thirtyOneBefore, thirtyBefore, thirtyAfter, thirtyOneAfter),
                reportAccounts
        );

        assertThat(matches)
                .extracting(RepurchaseMatch::lossTrade, RepurchaseMatch::matchTrade, RepurchaseMatch::daysFromLoss)
                .containsExactly(
                        tuple(loss, thirtyBefore, -30L),
                        tuple(loss, thirtyAfter, 30L)
                );
    }

    @Test
    void repurchaseWindowCrossesTheYearBoundary() {
        Trade decemberLoss = loss("AAPL").heldBetween(LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 20)).build();
        Trade januaryBuy = trade("AAPL").heldBetween(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 2, 1)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(decemberLoss), List.of(decemberLoss, januaryBuy), reportAccounts);

        assertThat(matches).singleElement().satisfies(match -> {
            assertThat(match.matchTrade()).isSameAs(januaryBuy);
            assertThat(match.daysFromLoss()).isEqualTo(21);
            assertThat(match.possibleSamePosition()).isFalse();
        });
    }

    @Test
    void repurchaseMatchesIgnoreReportFiltersAndIncludeTaxFreeAccounts() {
        Trade taxableLoss = loss("SHOP").account(ibkr).build();
        Trade taxFreeBuyOutsideFilters = trade("SHOP").account(tfsa).currency(Currency.CAD)
                .direction(TradeDirection.SHORT).openedOn(LocalDate.of(2025, 6, 10)).closedOn(LocalDate.of(2025, 6, 11))
                .build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(taxableLoss), List.of(taxableLoss, taxFreeBuyOutsideFilters), reportAccounts);

        assertThat(matches).singleElement()
                .satisfies(match -> assertThat(match.matchTrade()).isSameAs(taxFreeBuyOutsideFilters));
    }

    @Test
    void repurchaseLossesComeOnlyFromTaxableAccountsInTheFilteredSet() {
        Trade taxableLoss = loss("AAPL").account(ibkr).build();
        Trade unassignedLoss = loss("AAPL").build();
        Trade taxFreeLoss = loss("AAPL").account(tfsa).build();
        Trade taxableWin = trade("AAPL").account(ibkr).realizedPnl("15.00").build();
        Trade lossOutsideFilters = loss("AAPL").account(apex).build();
        List<Trade> filteredTrades = List.of(taxableLoss, unassignedLoss, taxFreeLoss, taxableWin);

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                filteredTrades,
                List.of(taxableLoss, unassignedLoss, taxFreeLoss, taxableWin, lossOutsideFilters),
                reportAccounts
        );

        assertThat(TaxReportService.repurchaseLossTrades(filteredTrades, reportAccounts))
                .containsExactly(taxableLoss, unassignedLoss);
        assertThat(matches).extracting(RepurchaseMatch::lossTrade).containsOnly(taxableLoss, unassignedLoss);
        assertThat(matches).extracting(RepurchaseMatch::matchTrade).contains(taxFreeLoss, lossOutsideFilters);
    }

    @Test
    void possibleSamePositionRequiresSameOpenDateAccountAndDirection() {
        LocalDate opened = LocalDate.of(2025, 6, 1);
        Trade loss = loss("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade samePosition = trade("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade otherAccount = trade("AAPL").account(apex).heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade unassigned = trade("AAPL").heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade otherDirection = trade("AAPL").account(ibkr).direction(TradeDirection.SHORT)
                .heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade nextDay = trade("AAPL").account(ibkr).heldBetween(opened.plusDays(1), LocalDate.of(2025, 6, 20)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(loss),
                List.of(loss, samePosition, otherAccount, unassigned, otherDirection, nextDay),
                reportAccounts
        );

        assertThat(matches)
                .filteredOn(RepurchaseMatch::possibleSamePosition)
                .extracting(RepurchaseMatch::matchTrade)
                .containsExactly(samePosition);
        assertThat(matches).hasSize(5);
    }

    @Test
    void possibleSamePositionWhenBothTradesAreUnassigned() {
        LocalDate opened = LocalDate.of(2025, 6, 1);
        Trade unassignedLoss = loss("AAPL").heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade unassignedRemainder = trade("AAPL").heldBetween(opened, LocalDate.of(2025, 6, 30)).build();
        Trade assignedSameDay = trade("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 30)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(unassignedLoss), List.of(unassignedLoss, unassignedRemainder, assignedSameDay), reportAccounts);

        assertThat(matches)
                .extracting(RepurchaseMatch::matchTrade, RepurchaseMatch::possibleSamePosition)
                .containsExactlyInAnyOrder(tuple(unassignedRemainder, true), tuple(assignedSameDay, false));
    }

    @Test
    void repurchaseReviewSortsByLossCloseLossIdMatchOpenThenMatchId() {
        // Tie-breaks compare id strings (PostgreSQL uuid order); UUID.compareTo would put 8000... and ffff... first.
        Trade lateLoss = loss("AAPL").id("00000000-0000-0000-0000-000000000001")
                .heldBetween(LocalDate.of(2025, 3, 1), LocalDate.of(2025, 3, 10)).build();
        Trade earlyLossHighId = loss("AAPL").id("ffffffff-0000-0000-0000-000000000002")
                .heldBetween(LocalDate.of(2025, 2, 1), LocalDate.of(2025, 3, 1)).build();
        Trade earlyLossLowId = loss("AAPL").id("10000000-0000-0000-0000-000000000003")
                .heldBetween(LocalDate.of(2025, 2, 2), LocalDate.of(2025, 3, 1)).build();
        Trade laterBuy = trade("AAPL").id("20000000-0000-0000-0000-000000000004")
                .heldBetween(LocalDate.of(2025, 3, 5), LocalDate.of(2025, 3, 20)).build();
        Trade earlierBuyHighId = trade("AAPL").id("80000000-0000-0000-0000-000000000005")
                .heldBetween(LocalDate.of(2025, 2, 20), LocalDate.of(2025, 3, 20)).build();
        Trade earlierBuyLowId = trade("AAPL").id("30000000-0000-0000-0000-000000000006")
                .heldBetween(LocalDate.of(2025, 2, 20), LocalDate.of(2025, 3, 20)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(lateLoss, earlyLossHighId, earlyLossLowId),
                List.of(laterBuy, earlierBuyHighId, earlierBuyLowId),
                reportAccounts
        );

        assertThat(matches)
                .extracting(RepurchaseMatch::lossTrade, RepurchaseMatch::matchTrade)
                .containsExactly(
                        tuple(earlyLossLowId, earlierBuyLowId),
                        tuple(earlyLossLowId, earlierBuyHighId),
                        tuple(earlyLossLowId, laterBuy),
                        tuple(earlyLossHighId, earlierBuyLowId),
                        tuple(earlyLossHighId, earlierBuyHighId),
                        tuple(earlyLossHighId, laterBuy),
                        tuple(lateLoss, earlierBuyLowId),
                        tuple(lateLoss, earlierBuyHighId),
                        tuple(lateLoss, laterBuy)
                );
    }

    @Test
    void repurchaseFlagCountSkipsLossesWhoseOnlyMatchesArePossibleSamePosition() {
        LocalDate opened = LocalDate.of(2025, 6, 1);
        Trade partialCloseLoss = loss("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade partialCloseRemainder = trade("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade rebuyLoss = loss("MSFT").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade rebuy = trade("MSFT").account(ibkr).heldBetween(LocalDate.of(2025, 6, 16), LocalDate.of(2025, 6, 25)).build();
        Trade mixedLoss = loss("NVDA").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade mixedRemainder = trade("NVDA").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade mixedRebuy = trade("NVDA").account(apex).heldBetween(LocalDate.of(2025, 6, 18), LocalDate.of(2025, 6, 25)).build();

        List<Trade> filtered = List.of(partialCloseLoss, rebuyLoss, mixedLoss);
        List<Trade> candidates =
                List.of(partialCloseLoss, partialCloseRemainder, rebuyLoss, rebuy, mixedLoss, mixedRemainder, mixedRebuy);

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(filtered, candidates, reportAccounts);

        assertThat(matches).hasSize(4);
        assertThat(TaxReportService.countRepurchasePairs(filtered, candidates, reportAccounts)).isEqualTo(4);
        assertThat(TaxReportService.countRepurchaseFlags(filtered, candidates, reportAccounts)).isEqualTo(2);
    }

    @Test
    void aDifferentInstrumentOpenedTheSameDayIsNotTheSamePosition() {
        LocalDate opened = LocalDate.of(2025, 6, 2);
        Trade stockLoss = loss("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 15)).build();
        Trade sameDayCall = trade("AAPL").account(ibkr).option(OptionType.CALL, "200", LocalDate.of(2025, 7, 18))
                .heldBetween(opened, LocalDate.of(2025, 6, 20)).build();
        Trade sameDayStock = trade("AAPL").account(ibkr).heldBetween(opened, LocalDate.of(2025, 6, 20)).build();

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(
                List.of(stockLoss), List.of(stockLoss, sameDayCall, sameDayStock), reportAccounts);

        assertThat(matches)
                .extracting(match -> match.matchTrade().getId(), RepurchaseMatch::possibleSamePosition)
                .containsExactlyInAnyOrder(tuple(sameDayCall.getId(), false), tuple(sameDayStock.getId(), true));
        assertThat(TaxReportService.countRepurchaseFlags(
                List.of(stockLoss), List.of(stockLoss, sameDayCall, sameDayStock), reportAccounts)).isEqualTo(1);
    }

    @Test
    void repurchaseWindowIncludesExactlyThirtyDaysEitherSideInAnyCandidateOrder() {
        Trade lossTrade = loss("AAPL").heldBetween(LocalDate.of(2025, 5, 1), LocalDate.of(2025, 6, 15)).build();
        Trade thirtyOneBefore = trade("AAPL").heldBetween(LocalDate.of(2025, 5, 15), LocalDate.of(2025, 5, 16)).build();
        Trade thirtyBefore = trade("AAPL").heldBetween(LocalDate.of(2025, 5, 16), LocalDate.of(2025, 5, 17)).build();
        Trade thirtyAfter = trade("AAPL").heldBetween(LocalDate.of(2025, 7, 15), LocalDate.of(2025, 7, 16)).build();
        Trade thirtyOneAfter = trade("AAPL").heldBetween(LocalDate.of(2025, 7, 16), LocalDate.of(2025, 7, 17)).build();
        Trade otherSymbol = trade("MSFT").heldBetween(LocalDate.of(2025, 6, 15), LocalDate.of(2025, 6, 16)).build();
        // Deliberately out of open-date order: candidates arrive unsorted from the database.
        List<Trade> candidates = List.of(thirtyOneAfter, lossTrade, thirtyAfter, otherSymbol, thirtyBefore, thirtyOneBefore);

        List<RepurchaseMatch> matches = TaxReportService.reviewRepurchases(List.of(lossTrade), candidates, reportAccounts);

        assertThat(matches)
                .extracting(match -> match.matchTrade().getId(), RepurchaseMatch::daysFromLoss)
                .containsExactly(tuple(thirtyBefore.getId(), -30L), tuple(thirtyAfter.getId(), 30L));
        assertThat(TaxReportService.countRepurchasePairs(List.of(lossTrade), candidates, reportAccounts)).isEqualTo(2);
    }

    @Test
    void allYearsSummaryBreaksTradesOutByYearInOrder() {
        TaxReportSummaryResponse summary = TaxReportService.buildSummary(null, List.of(
                trade("AAPL").closedOn(LocalDate.of(2024, 3, 5)).realizedPnl("10.00").build(),
                trade("SHOP").currency(Currency.CAD).closedOn(LocalDate.of(2025, 1, 3)).realizedPnl("-4.00").build(),
                trade("AAPL").closedOn(LocalDate.of(2025, 12, 30)).realizedPnl("6.00").build()
        ), List.of(), reportAccounts, 0);

        assertThat(summary.taxYear()).isNull();
        assertThat(summary.years())
                .extracting(SummaryRow::key, SummaryRow::currency, SummaryRow::tradeCount,
                        row -> row.netRealizedPnl().toPlainString())
                .containsExactly(
                        tuple("2024", Currency.USD, 1, "10.00"),
                        tuple("2025", Currency.CAD, 1, "-4.00"),
                        tuple("2025", Currency.USD, 1, "6.00")
                );
        assertThat(summary.months()).extracting(SummaryRow::key)
                .containsExactly("2024-03", "2025-01", "2025-12");
    }

    @Test
    void marginInterestAccruedCountsOnlyTheDaysInsideTheTaxYearPerCurrency() {
        // 1000 notional at 36.5% accrues 1.00 a day.
        Trade acrossYearEnd = trade("MSFT").quantity("10").prices("100.00", "110.00").marginRate("36.50")
                .heldBetween(LocalDate.of(2024, 12, 22), LocalDate.of(2025, 1, 11)).build();
        Trade closesNextYear = trade("SHOP").currency(Currency.CAD).quantity("10").prices("100.00", "90.00")
                .marginRate("36.50").heldBetween(LocalDate.of(2025, 12, 27), LocalDate.of(2026, 2, 1)).build();
        Trade sameDay = trade("AAPL").quantity("10").prices("100.00", "90.00").marginRate("36.50")
                .heldBetween(LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 1)).build();

        List<MarginInterestAccrued> accrued = TaxReportService.marginInterestAccrued(
                2025, List.of(acrossYearEnd, closesNextYear, sameDay));

        assertThat(accrued)
                .extracting(MarginInterestAccrued::currency, MarginInterestAccrued::tradeCount,
                        row -> row.marginInterest().toPlainString())
                .containsExactly(
                        tuple(Currency.CAD, 1, "5.00"),
                        tuple(Currency.USD, 1, "10.00")
                );
    }

    @Test
    void marginInterestAccruedForAllYearsIsEachTradesWholeHolding() {
        Trade acrossYearEnd = trade("MSFT").quantity("10").prices("100.00", "110.00").marginRate("36.50")
                .heldBetween(LocalDate.of(2024, 12, 22), LocalDate.of(2025, 1, 11)).build();

        List<MarginInterestAccrued> accrued = TaxReportService.marginInterestAccrued(null, List.of(acrossYearEnd));

        assertThat(accrued).singleElement()
                .satisfies(row -> assertThat(row.marginInterest()).isEqualByComparingTo("20.00"));
    }

    @Test
    void selectedFiltersTrimUpperCaseAndDeduplicateAndDefaultUnassignedToFalse() {
        UUID accountId = UUID.randomUUID();
        SelectedFilters filters = SelectedFilters.of(new TaxReportFilters(
                2025,
                Arrays.asList(accountId, null, accountId),
                null,
                Arrays.asList(" aapl ", "AAPL", "", null, "msft"),
                List.of(AssetType.OPTION, AssetType.STOCK),
                null,
                List.of()
        ));

        assertThat(filters.taxYear()).isEqualTo(2025);
        assertThat(filters.accountIds()).containsExactly(accountId);
        assertThat(filters.includeUnassigned()).isFalse();
        assertThat(filters.symbols()).containsExactly("AAPL", "MSFT");
        assertThat(filters.assetTypes()).containsExactly(AssetType.STOCK, AssetType.OPTION);
        assertThat(filters.currencies()).isEmpty();
        assertThat(filters.directions()).isEmpty();
        assertThat(SelectedFilters.of(null).taxYear()).isNull();
    }

    @Test
    void exportFilenameNamesTheYearOrAllYears() {
        assertThat(filename(filters(2025, List.of(), false, List.of())))
                .isEqualTo("tradelog-2025-trade-ledger.csv");
        assertThat(filename(filters(null, List.of(), false, List.of())))
                .isEqualTo("tradelog-all-years-trade-ledger.csv");
    }

    @Test
    void exportFilenameNamesSelectedAccountsAndSymbols() {
        assertThat(filename(filters(2025, List.of(tfsa.getId()), false, List.of("aapl"))))
                .isEqualTo("tradelog-2025-trade-ledger-wealthsimple-tfsa-AAPL.csv");
        assertThat(filename(filters(null, List.of(ibkr.getId()), true, List.of("BRK.B", "SPY"))))
                .isEqualTo("tradelog-all-years-trade-ledger-ibkr-unassigned-BRK-B-SPY.csv");
        assertThat(filename(filters(2025, List.of(), true, List.of())))
                .isEqualTo("tradelog-2025-trade-ledger-unassigned.csv");
    }

    @Test
    void exportFilenameCountsLongSelectionsAndAddsOtherFilters() {
        SelectedFilters manyAccountsAndSymbols = filters(
                2025, List.of(ibkr.getId(), tfsa.getId(), apex.getId()), false, List.of("A", "B", "C", "D"));
        SelectedFilters enumFilters = new SelectedFilters(2025, java.util.Set.of(), false, java.util.Set.of(),
                java.util.Set.of(AssetType.OPTION), java.util.Set.of(Currency.CAD), java.util.Set.of(TradeDirection.SHORT));

        assertThat(filename(manyAccountsAndSymbols)).isEqualTo("tradelog-2025-trade-ledger-3-accounts-4-symbols.csv");
        assertThat(filename(enumFilters)).isEqualTo("tradelog-2025-trade-ledger-option-cad-short.csv");
    }

    @Test
    void exportFilenameFallsBackForUnnameableOrOverlongSelections() {
        Account accented = account("Épargne", false);
        Account symbolsOnly = account("€€€", false);
        Account longName = account("A very long account name that goes on", false);
        Account otherLongName = account("Another very long account name here", false);
        ReportAccounts accounts = ReportAccounts.of(List.of(accented, symbolsOnly, longName, otherLongName));

        assertThat(TaxReportService.exportFilename(TaxReportExportType.TRANSACTIONS,
                filters(2025, List.of(accented.getId(), symbolsOnly.getId()), false, List.of()), accounts))
                .isEqualTo("tradelog-2025-transactions-epargne-account.csv");
        assertThat(TaxReportService.exportFilename(TaxReportExportType.TRANSACTIONS,
                filters(2025, List.of(longName.getId(), otherLongName.getId()), false, List.of("ABCDEFGHIJKL")), accounts))
                .isEqualTo("tradelog-2025-transactions-filtered.csv");
    }

    @Test
    void computedReportFilenamesEndInTheirFormat() {
        assertThat(TaxReportService.exportFilename(TaxReportExportType.PDF_REPORT,
                filters(2025, List.of(), false, List.of("AAPL")), reportAccounts))
                .isEqualTo("tradelog-2025-report-AAPL.pdf");
        assertThat(TaxReportService.exportFilename(TaxReportExportType.WORKBOOK,
                filters(null, List.of(), false, List.of()), reportAccounts))
                .isEqualTo("tradelog-all-years-workbook.xlsx");
    }

    @Test
    void positionsRoundUpEachSymbolInstrumentDirectionAndCurrency() {
        LocalDate expiry = LocalDate.of(2025, 6, 20);
        List<Trade> trades = List.of(
                trade("MSFT").quantity("5").prices("400.00", "410.00").build(),
                trade("AAPL").quantity("10").prices("100.00", "110.00").fees("1.00")
                        .heldBetween(LocalDate.of(2025, 3, 1), LocalDate.of(2025, 3, 11)).build(),
                trade("AAPL").quantity("30").prices("90.00", "95.00").fees("2.00")
                        .heldBetween(LocalDate.of(2025, 4, 1), LocalDate.of(2025, 4, 21)).build(),
                trade("AAPL").option(OptionType.CALL, "150", expiry).direction(TradeDirection.SHORT)
                        .quantity("2").prices("3.10", "1.10").build(),
                trade("AAPL").option(OptionType.CALL, "160", expiry).direction(TradeDirection.SHORT)
                        .quantity("1").prices("2.00", "2.50").build(),
                trade("AAPL").currency(Currency.CAD).quantity("1").prices("10.00", "9.00").build()
        );

        List<PositionSummaryRow> positions = TaxReportService.summarizePositions(trades);

        assertThat(positions)
                .extracting(PositionSummaryRow::symbol, PositionSummaryRow::instrument, PositionSummaryRow::direction,
                        PositionSummaryRow::currency)
                .containsExactly(
                        tuple("AAPL", TaxReportInstrument.STOCK, TradeDirection.LONG, Currency.CAD),
                        tuple("AAPL", TaxReportInstrument.STOCK, TradeDirection.LONG, Currency.USD),
                        tuple("AAPL", TaxReportInstrument.OPTION_CALL, TradeDirection.SHORT, Currency.USD),
                        tuple("MSFT", TaxReportInstrument.STOCK, TradeDirection.LONG, Currency.USD)
                );
        PositionSummaryRow longStock = positions.get(1);
        assertThat(longStock.tradeCount()).isEqualTo(2);
        assertThat(longStock.winningTrades()).isEqualTo(2);
        assertThat(longStock.quantity().toPlainString()).isEqualTo("40");
        assertThat(longStock.averageBuyPrice()).isEqualByComparingTo("92.50");
        assertThat(longStock.averageSellPrice()).isEqualByComparingTo("98.75");
        assertThat(longStock.totalBought().toPlainString()).isEqualTo("3700.00");
        assertThat(longStock.totalSold().toPlainString()).isEqualTo("3950.00");
        assertThat(longStock.fees().toPlainString()).isEqualTo("3.00");
        assertThat(longStock.netRealizedPnl().toPlainString()).isEqualTo("247.00");
        assertThat(longStock.averageNetPnlPerTrade().toPlainString()).isEqualTo("123.50");
        assertThat(longStock.averageNetPnlPerUnit().toPlainString()).isEqualTo("6.18");
        assertThat(longStock.averageDaysHeld().toPlainString()).isEqualTo("15.0");

        PositionSummaryRow shortCalls = positions.get(2);
        assertThat(shortCalls.tradeCount()).isEqualTo(2);
        assertThat(shortCalls.winningTrades()).isEqualTo(1);
        assertThat(shortCalls.losingTrades()).isEqualTo(1);
        assertThat(shortCalls.quantity().toPlainString()).isEqualTo("3");
        assertThat(shortCalls.averageSellPrice().toPlainString()).isEqualTo("2.7333");
        assertThat(shortCalls.averageBuyPrice().toPlainString()).isEqualTo("1.5667");
        // Premium collected and the cost of buying back, per 100-share contract.
        assertThat(shortCalls.totalSold().toPlainString()).isEqualTo("820.00");
        assertThat(shortCalls.totalBought().toPlainString()).isEqualTo("470.00");
        assertThat(shortCalls.netRealizedPnl().toPlainString()).isEqualTo("350.00");
        assertThat(shortCalls.averageNetPnlPerTrade().toPlainString()).isEqualTo("175.00");
        assertThat(shortCalls.averageNetPnlPerUnit().toPlainString()).isEqualTo("116.67");
        assertThat(shortCalls.averageDaysHeld().toPlainString()).isEqualTo("0.0");
    }

    @Test
    void summaryCarriesThePositionsOfTheFilteredTrades() {
        TaxReportSummaryResponse summary = summarize(List.of(trade("AAPL").build(), trade("AAPL").build()));

        assertThat(summary.positions()).singleElement()
                .satisfies(row -> assertThat(row.tradeCount()).isEqualTo(2));
    }

    @Test
    void describeFiltersNamesTheYearAccountsSymbolsAndOtherFilters() {
        SelectedFilters everything = SelectedFilters.of(null);
        SelectedFilters narrowed = new SelectedFilters(2025, new java.util.LinkedHashSet<>(List.of(ibkr.getId())), true,
                new java.util.LinkedHashSet<>(List.of("AAPL", "MSFT")), java.util.Set.of(AssetType.OPTION),
                java.util.Set.of(Currency.CAD), java.util.Set.of(TradeDirection.SHORT));

        assertThat(TaxReportService.describeFilters(everything, reportAccounts))
                .isEqualTo("All years · All accounts · All symbols");
        assertThat(TaxReportService.describeFilters(narrowed, reportAccounts))
                .isEqualTo("2025 · IBKR, Unassigned · AAPL, MSFT · Options, CAD, Short");
    }

    private String filename(SelectedFilters filters) {
        return TaxReportService.exportFilename(TaxReportExportType.TRADE_LEDGER, filters, reportAccounts);
    }

    private static SelectedFilters filters(Integer taxYear, List<UUID> accountIds, boolean includeUnassigned, List<String> symbols) {
        return SelectedFilters.of(new TaxReportFilters(taxYear, accountIds, includeUnassigned, symbols, null, null, null));
    }

    private TaxReportSummaryResponse summarize(List<Trade> trades) {
        return TaxReportService.buildSummary(TAX_YEAR, trades, List.of(), reportAccounts, 0);
    }

    private static ReportFixtures.TradeBuilder loss(String symbol) {
        return trade(symbol).heldBetween(LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 15)).realizedPnl("-25.00");
    }
}
