package com.transactionapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.constants.TradeHistoryAction;
import com.transactionapi.constants.TradeSortDirection;
import com.transactionapi.constants.TradeSortField;
import com.transactionapi.dto.AccountStatsResponse;
import com.transactionapi.dto.AggregateStatsResponse;
import com.transactionapi.dto.InferredAccountTradeCountsResponse;
import com.transactionapi.dto.PagedResponse;
import com.transactionapi.dto.PnlSummaryResponse;
import com.transactionapi.dto.TradeCountStatsResponse;
import com.transactionapi.dto.TradeRequest;
import com.transactionapi.dto.TradeResponse;
import com.transactionapi.model.Account;
import com.transactionapi.model.TradeHistory;
import com.transactionapi.repository.AccountRepository;
import com.transactionapi.repository.TradeHistoryRepository;
import com.transactionapi.repository.TradeRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest
@ActiveProfiles("test")
class TradeServiceTest {

    private static final String USER_ID = "test-user";

    @Autowired
    private TradeService tradeService;

    @Autowired
    private TradeRepository tradeRepository;

    @Autowired
    private TradeHistoryRepository tradeHistoryRepository;

    @Autowired
    private AccountRepository accountRepository;

    @BeforeEach
    void cleanDb() {
        tradeHistoryRepository.deleteAll();
        tradeRepository.deleteAll();
        accountRepository.deleteAll();
    }

    @Test
    void calculatesPnlForShortOption() {
        TradeRequest request = new TradeRequest(
                "AAPL",
                AssetType.OPTION,
                Currency.USD,
                TradeDirection.SHORT,
                2,
                new BigDecimal("3.10"),
                new BigDecimal("1.10"),
                new BigDecimal("4.00"),
                OptionType.CALL,
                new BigDecimal("100"),
                LocalDate.of(2024, 12, 20),
                LocalDate.of(2024, 5, 1),
                LocalDate.of(2024, 5, 1),
                "covered call"
        );

        TradeResponse response = tradeService.createTrade(request, USER_ID);

        assertThat(response.realizedPnl()).isEqualByComparingTo("396.00");
    }

    @Test
    void recordsHistoryForCreateEditAndDelete() {
        TradeResponse created = tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("102.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 2),
                        "initial"
                ),
                USER_ID
        );

        tradeService.updateTrade(
                created.id(),
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("10.00"),
                        new BigDecimal("13.00"),
                        new BigDecimal("1.00"),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 3),
                        LocalDate.of(2024, 5, 4),
                        "updated"
                ),
                USER_ID
        );

        tradeService.deleteTrade(created.id(), USER_ID);

        List<TradeHistory> history = tradeHistoryRepository.findByTradeIdOrderByActionAtAsc(created.id());

        assertThat(history).hasSize(3);
        assertThat(history).extracting(TradeHistory::getAction)
                .containsExactlyInAnyOrder(
                        TradeHistoryAction.CREATE,
                        TradeHistoryAction.EDIT,
                        TradeHistoryAction.DELETE
                );

        TradeHistory createHistory = history.stream()
                .filter(entry -> entry.getAction() == TradeHistoryAction.CREATE)
                .findFirst()
                .orElseThrow();
        assertThat(createHistory.getUserId()).isEqualTo(USER_ID);
        assertThat(createHistory.getSymbol()).isEqualTo("AAPL");
        assertThat(createHistory.getQuantity()).isEqualByComparingTo("10");
        assertThat(createHistory.getRealizedPnl()).isEqualByComparingTo("20.00");
        assertThat(createHistory.getTradeCreatedAt()).isNotNull();
        assertThat(createHistory.getTradeUpdatedAt()).isNotNull();
        assertThat(createHistory.getActionAt()).isNotNull();

        TradeHistory editHistory = history.stream()
                .filter(entry -> entry.getAction() == TradeHistoryAction.EDIT)
                .findFirst()
                .orElseThrow();
        assertThat(editHistory.getSymbol()).isEqualTo("MSFT");
        assertThat(editHistory.getQuantity()).isEqualByComparingTo("5");
        assertThat(editHistory.getRealizedPnl()).isEqualByComparingTo("14.00");
        assertThat(editHistory.getNotes()).isEqualTo("updated");

        TradeHistory deleteHistory = history.stream()
                .filter(entry -> entry.getAction() == TradeHistoryAction.DELETE)
                .findFirst()
                .orElseThrow();
        assertThat(deleteHistory.getSymbol()).isEqualTo("MSFT");
        assertThat(deleteHistory.getQuantity()).isEqualByComparingTo("5");
        assertThat(deleteHistory.getNotes()).isEqualTo("updated");
        assertThat(tradeRepository.findById(created.id())).isEmpty();
    }

    @Test
    void returnsDetailedTradeTimesFromTradeAuditTimestamps() {
        TradeRequest createdRequest = new TradeRequest(
                "AAPL",
                AssetType.STOCK,
                Currency.USD,
                TradeDirection.LONG,
                10,
                new BigDecimal("100.00"),
                new BigDecimal("102.00"),
                BigDecimal.ZERO,
                null,
                null,
                null,
                LocalDate.of(2024, 5, 1),
                LocalDate.of(2024, 5, 2),
                "initial"
        );

        TradeResponse created = tradeService.createTrade(createdRequest, USER_ID);
        assertThat(created.inferredOpenedAt()).isEqualTo(created.createdAt());
        assertThat(created.inferredClosedAt()).isEqualTo(created.updatedAt());

        TradeResponse updated = tradeService.updateTrade(
                created.id(),
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("102.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 2),
                        "notes only"
                ),
                USER_ID
        );

        assertThat(updated.inferredOpenedAt()).isEqualTo(updated.createdAt());
        assertThat(updated.inferredClosedAt()).isEqualTo(updated.updatedAt());
    }

    @Test
    void createsTradeWithoutAccountWhenAccountIsNotProvided() {
        TradeRequest request = new TradeRequest(
                "NVDA",
                AssetType.STOCK,
                Currency.USD,
                TradeDirection.LONG,
                1,
                new BigDecimal("100.00"),
                new BigDecimal("110.00"),
                BigDecimal.ZERO,
                null,
                null,
                null,
                LocalDate.of(2024, 5, 1),
                LocalDate.of(2024, 5, 1),
                null
        );

        TradeResponse response = tradeService.createTrade(request, USER_ID);

        assertThat(response.accountId()).isNull();
    }

    @Test
    void assignsAccountToTradeWhenOwnedByUser() {
        Account account = new Account();
        account.setUserId(USER_ID);
        account.setName("Wealthsimple");
        account.setDefaultStockFees(BigDecimal.ZERO);
        account.setDefaultOptionFees(new BigDecimal("1.25"));
        account.setDefaultMarginRateUsd(new BigDecimal("6.25"));
        account.setDefaultMarginRateCad(new BigDecimal("6.25"));
        Account savedAccount = accountRepository.save(account);

        TradeRequest request = new TradeRequest(
                "SHOP",
                AssetType.STOCK,
                Currency.CAD,
                TradeDirection.LONG,
                10,
                new BigDecimal("80.00"),
                new BigDecimal("81.00"),
                new BigDecimal("0.00"),
                new BigDecimal("6.25"),
                savedAccount.getId(),
                null,
                null,
                null,
                LocalDate.of(2024, 8, 20),
                LocalDate.of(2024, 8, 22),
                null
        );

        TradeResponse response = tradeService.createTrade(request, USER_ID);

        assertThat(response.accountId()).isEqualTo(savedAccount.getId());
    }

    @Test
    void rejectsTradeWhenAccountBelongsToDifferentUser() {
        Account account = new Account();
        account.setUserId("different-user");
        account.setName("Questrade");
        account.setDefaultStockFees(new BigDecimal("0.99"));
        account.setDefaultOptionFees(new BigDecimal("2.49"));
        account.setDefaultMarginRateUsd(new BigDecimal("8.00"));
        account.setDefaultMarginRateCad(new BigDecimal("8.00"));
        Account savedAccount = accountRepository.save(account);

        TradeRequest request = new TradeRequest(
                "QQQ",
                AssetType.STOCK,
                Currency.USD,
                TradeDirection.SHORT,
                3,
                new BigDecimal("300.00"),
                new BigDecimal("290.00"),
                new BigDecimal("0.99"),
                new BigDecimal("8.00"),
                savedAccount.getId(),
                null,
                null,
                null,
                LocalDate.of(2024, 9, 2),
                LocalDate.of(2024, 9, 6),
                null
        );

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> tradeService.createTrade(request, USER_ID));

        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exception.getReason()).isEqualTo("Account not found");
    }

    @Test
    void rejectsTradeWhenAccountDoesNotExist() {
        TradeRequest request = new TradeRequest(
                "TSLA",
                AssetType.STOCK,
                Currency.USD,
                TradeDirection.LONG,
                2,
                new BigDecimal("200.00"),
                new BigDecimal("210.00"),
                BigDecimal.ZERO,
                new BigDecimal("5.00"),
                UUID.randomUUID(),
                null,
                null,
                null,
                LocalDate.of(2024, 7, 1),
                LocalDate.of(2024, 7, 2),
                null
        );

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> tradeService.createTrade(request, USER_ID));

        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exception.getReason()).isEqualTo("Account not found");
    }

    @Test
    void rejectsOptionsWithoutRequiredFields() {
        TradeRequest incomplete = new TradeRequest(
                "QQQ",
                AssetType.OPTION,
                Currency.USD,
                TradeDirection.LONG,
                1,
                new BigDecimal("2.00"),
                new BigDecimal("2.50"),
                BigDecimal.ZERO,
                null,
                null,
                null,
                LocalDate.now(),
                LocalDate.now(),
                null
        );

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> tradeService.createTrade(incomplete, USER_ID));

        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void summarizesPnlByDayAndMonth() {
        // May 1: +20
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("12.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 1),
                        null
                ),
                USER_ID
        );

        // May 2: -30
        tradeService.createTrade(
                new TradeRequest(
                        "AMD",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.SHORT,
                        5,
                        new BigDecimal("50.00"),
                        new BigDecimal("55.00"),
                        new BigDecimal("5.00"),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 2),
                        LocalDate.of(2024, 5, 2),
                        "stop out"
                ),
                USER_ID
        );

        // June 1: +99
        tradeService.createTrade(
                new TradeRequest(
                        "SPY",
                        AssetType.OPTION,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1.50"),
                        new BigDecimal("2.50"),
                        new BigDecimal("1.00"),
                        OptionType.CALL,
                        new BigDecimal("500"),
                        LocalDate.of(2024, 6, 30),
                        LocalDate.of(2024, 6, 1),
                        LocalDate.of(2024, 6, 1),
                        null
                ),
                USER_ID
        );

        PnlSummaryResponse summary = tradeService.summarize(USER_ID, null);

        assertThat(summary.totalPnl()).isEqualByComparingTo("89.00");
        assertThat(summary.tradeCount()).isEqualTo(3);
        assertThat(summary.pnlPercent()).isEqualByComparingTo("17.80");

        assertThat(summary.daily()).extracting(bucket -> bucket.period())
                .containsExactly("2024-06-01", "2024-05-02", "2024-05-01");
        assertThat(summary.daily()).extracting(bucket -> bucket.pnl().toPlainString())
                .containsExactly("99.00", "-30.00", "20.00");
        assertThat(summary.daily()).extracting(bucket -> bucket.pnlPercent().toPlainString())
                .containsExactly("66.00", "-12.00", "20.00");

        assertThat(summary.monthly()).extracting(bucket -> bucket.period())
                .containsExactly("2024-06", "2024-05");
        assertThat(summary.monthly()).extracting(bucket -> bucket.pnl().toPlainString())
                .containsExactly("99.00", "-10.00");
        assertThat(summary.monthly()).extracting(bucket -> bucket.pnlPercent().toPlainString())
                .containsExactly("66.00", "-2.86");
    }

    @Test
    void summaryBucketsIncludeMarginFees() {
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        new BigDecimal("36.50"),
                        null,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 1),
                        LocalDate.of(2024, 1, 11),
                        null
                ),
                USER_ID
        );

        PnlSummaryResponse summary = tradeService.summarize(USER_ID, YearMonth.of(2024, 1));

        assertThat(summary.totalPnl()).isEqualByComparingTo("90.00");
        assertThat(summary.daily()).singleElement()
                .satisfies(bucket -> assertThat(bucket.marginFee()).isEqualByComparingTo("10.00"));
        assertThat(summary.monthly()).singleElement()
                .satisfies(bucket -> assertThat(bucket.marginFee()).isEqualByComparingTo("10.00"));
    }

    @Test
    void summaryNetsOnlyTheClosingMonthsMarginOnTheCloseDate() {
        // $1,000 notional at 36.5% accrues $1.00/day: 17 days in Jan, 29 in Feb, 9 in Mar.
        createMarginTrade(LocalDate.of(2024, 1, 15), LocalDate.of(2024, 3, 10));

        assertThat(tradeService.summarize(USER_ID, YearMonth.of(2024, 1)).daily()).isEmpty();
        assertThat(tradeService.summarize(USER_ID, YearMonth.of(2024, 2)).daily()).isEmpty();

        PnlSummaryResponse march = tradeService.summarize(USER_ID, YearMonth.of(2024, 3));
        assertThat(march.tradeCount()).isEqualTo(1);
        assertThat(march.totalPnl()).isEqualByComparingTo("91.00");
        assertThat(march.daily()).singleElement().satisfies(bucket -> {
            assertThat(bucket.period()).isEqualTo("2024-03-10");
            assertThat(bucket.trades()).isEqualTo(1);
            assertThat(bucket.pnl()).isEqualByComparingTo("91.00");
            assertThat(bucket.marginFee()).isEqualByComparingTo("9.00");
        });
        assertThat(march.monthly()).singleElement()
                .satisfies(bucket -> assertThat(bucket.marginFee()).isEqualByComparingTo("9.00"));
    }

    @Test
    void scopedStatsChargeMarginToTheYearItAccruesAndKeepTradesOnTheCloseDate() {
        // $1 per day, including the open date and excluding the close date.
        createMarginTrade(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 11));

        AggregateStatsResponse openingYear = tradeService.getScopedAggregateStats(USER_ID, 2026, null, null);
        assertThat(openingYear.marginFee()).isEqualByComparingTo("31.00");
        assertThat(openingYear.tradeCount()).isZero();
        assertThat(openingYear.totalPnl()).isEqualByComparingTo("-31.00");
        assertThat(openingYear.pnlPercent()).isNull();
        assertThat(openingYear.bestMonth()).isNull();
        assertThat(openingYear.bestDay()).isNull();

        AggregateStatsResponse closingYear = tradeService.getScopedAggregateStats(
                USER_ID, 2027, YearMonth.of(2027, 1), null
        );
        assertThat(closingYear.marginFee()).isEqualByComparingTo("10.00");
        assertThat(closingYear.tradeCount()).isOne();
        assertThat(closingYear.totalPnl()).isEqualByComparingTo("90.00");
        assertThat(closingYear.pnlPercent()).isEqualByComparingTo("9.00");
    }

    @Test
    void closingOnJanuaryFirstLeavesAllTheMarginInThePriorYear() {
        createMarginTrade(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1));

        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2026, null, null).totalPnl())
                .isEqualByComparingTo("-31.00");
        AggregateStatsResponse closingYear = tradeService.getScopedAggregateStats(USER_ID, 2027, null, null);
        assertThat(closingYear.totalPnl()).isEqualByComparingTo("100.00");
        assertThat(closingYear.marginFee()).isZero();
    }

    @Test
    void bestMonthAndBestDayMatchTheCalendarBuckets() {
        // $1 per day: 61 days before March and 9 days in March.
        createMarginTrade(LocalDate.of(2026, 12, 30), LocalDate.of(2027, 3, 10));

        PnlSummaryResponse march = tradeService.summarize(USER_ID, YearMonth.of(2027, 3));
        assertThat(march.totalPnl()).isEqualByComparingTo("91.00");

        AggregateStatsResponse year = tradeService.getScopedAggregateStats(USER_ID, 2027, null, null);
        assertThat(year.bestMonth()).isEqualTo(march.monthly().getFirst());
        assertThat(year.bestDay()).isEqualTo(march.daily().getFirst());
        assertThat(tradeService.getScopedAggregateStats(USER_ID, null, null, LocalDate.of(2027, 3, 10)).bestDay())
                .isEqualTo(march.daily().getFirst());
        assertThat(year.totalPnl()).isEqualByComparingTo("32.00");
    }

    @Test
    void accountAndTaxablePnlChargeMarginToTheYearItAccrues() {
        Account taxableAccount = createAccount("Interactive Brokers");
        Account taxFreeAccount = createAccount("Questrade TFSA");
        taxFreeAccount.setTaxFree(true);
        accountRepository.save(taxFreeAccount);
        createMarginTrade(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 11), taxableAccount.getId());
        createMarginTrade(LocalDate.of(2026, 12, 22), LocalDate.of(2027, 1, 6), taxFreeAccount.getId());

        assertThat(tradeService.getTaxablePnl(USER_ID, 2026).totalPnl()).isEqualByComparingTo("-31.00");
        assertThat(tradeService.getTaxablePnl(USER_ID, 2027).totalPnl()).isEqualByComparingTo("90.00");

        List<AccountStatsResponse> openingYear = tradeService.getAccountStats(USER_ID, 2026);
        assertThat(openingYear).extracting(AccountStatsResponse::accountName)
                .containsExactly("Questrade TFSA", "Interactive Brokers");
        assertThat(openingYear).extracting(stats -> stats.totalPnl().toPlainString())
                .containsExactly("-10.00", "-31.00");
        assertThat(openingYear).allSatisfy(stats -> {
            assertThat(stats.tradeCount()).isZero();
            assertThat(stats.averageTradePnl()).isZero();
        });

        List<AccountStatsResponse> closingYear = tradeService.getAccountStats(USER_ID, 2027);
        assertThat(closingYear).extracting(stats -> stats.totalPnl().toPlainString())
                .containsExactly("95.00", "90.00");
        assertThat(closingYear).extracting(AccountStatsResponse::tradeCount).containsExactly(1, 1);
    }

    @Test
    void cadMarginHeldAcrossYearsAddsUpToTheRecordedPnl() {
        TradeResponse trade = tradeService.createTrade(new TradeRequest(
                "SHOP", AssetType.STOCK, Currency.CAD, TradeDirection.LONG, 10,
                new BigDecimal("100.00"), new BigDecimal("110.00"), BigDecimal.ZERO, new BigDecimal("36.50"),
                null, null, null, null, LocalDate.of(2025, 11, 1), LocalDate.of(2027, 1, 11), null
        ), USER_ID);

        AggregateStatsResponse closingYear = tradeService.getScopedAggregateStats(USER_ID, 2027, null, null);
        BigDecimal allYears = List.of(2025, 2026, 2027).stream()
                .map(year -> tradeService.getScopedAggregateStats(USER_ID, year, null, null).totalPnl())
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertThat(allYears).isEqualByComparingTo(
                trade.realizedPnl().multiply(closingYear.cadToUsdRate()).setScale(2, RoundingMode.HALF_UP)
        );
        assertThat(closingYear.totalPnl()).isEqualByComparingTo(
                tradeService.summarize(USER_ID, YearMonth.of(2027, 1)).totalPnl()
        );
    }

    @Test
    void scopedMarginIncludesAnEntireLeapYearAndStopsBeforeJanuaryFirst() {
        createMarginTrade(LocalDate.of(2027, 12, 31), LocalDate.of(2029, 1, 1));

        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2027, null, null).marginFee())
                .isEqualByComparingTo("1.00");
        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2028, null, null).marginFee())
                .isEqualByComparingTo("366.00");
        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2029, null, null).marginFee()).isZero();
        assertThat(tradeService.getScopedAggregateStats("other-user", 2028, null, null).marginFee()).isZero();
    }

    @Test
    void extendingTheCloseDateKeepsPriorYearCentsAndJanuaryMatchesTheAnnualCharge() {
        TradeResponse trade = tradeService.createTrade(new TradeRequest(
                "MSFT", AssetType.STOCK, Currency.USD, TradeDirection.LONG, 100,
                new BigDecimal("100.00"), new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("4.00"),
                null, null, null, null, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1), null
        ), USER_ID);
        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2026, null, null).marginFee())
                .isEqualByComparingTo("33.97");

        tradeService.moveTradesToClosedAt(List.of(trade.id()), LocalDate.of(2027, 1, 15), USER_ID);

        assertThat(tradeService.getScopedAggregateStats(USER_ID, 2026, null, null).marginFee())
                .isEqualByComparingTo("33.97");
        AggregateStatsResponse closingYear = tradeService.getScopedAggregateStats(USER_ID, 2027, null, null);
        assertThat(closingYear.totalPnl()).isEqualByComparingTo("-15.35");
        assertThat(closingYear.marginFee()).isEqualByComparingTo("15.35");
        PnlSummaryResponse january = tradeService.summarize(USER_ID, YearMonth.of(2027, 1));
        assertThat(january.monthly().getFirst().marginFee()).isEqualByComparingTo(closingYear.marginFee());
        assertThat(january.totalPnl()).isEqualByComparingTo("-15.35");
    }

    private void createMarginTrade(LocalDate openedAt, LocalDate closedAt) {
        createMarginTrade(openedAt, closedAt, null);
    }

    private void createMarginTrade(LocalDate openedAt, LocalDate closedAt, UUID accountId) {
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        new BigDecimal("36.50"),
                        accountId,
                        null,
                        null,
                        null,
                        openedAt,
                        closedAt,
                        null
                ),
                USER_ID
        );
    }

    @Test
    void paginatesTradesDescendingByCloseDate() {
        tradeService.createTrade(
                new TradeRequest(
                        "AAA",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "BBB",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 12),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "CCC",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 11),
                        null
                ),
                USER_ID
        );

        PagedResponse<TradeResponse> pageOne = tradeService.listTrades(USER_ID, 0, 2);
        assertThat(pageOne.items()).hasSize(2);
        assertThat(pageOne.items()).extracting(TradeResponse::symbol)
                .containsExactly("BBB", "CCC");
        assertThat(pageOne.hasNext()).isTrue();

        PagedResponse<TradeResponse> pageTwo = tradeService.listTrades(USER_ID, 1, 2);
        assertThat(pageTwo.items()).hasSize(1);
        assertThat(pageTwo.items().getFirst().symbol()).isEqualTo("AAA");
        assertThat(pageTwo.hasNext()).isFalse();
        assertThat(pageTwo.hasPrevious()).isTrue();
    }

    @Test
    void paginatesTradesUsingRequestedSortOrder() {
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 12),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "TSLA",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 11),
                        null
                ),
                USER_ID
        );

        PagedResponse<TradeResponse> sorted = tradeService.listTrades(
                USER_ID,
                0,
                5,
                null,
                null,
                TradeSortField.SYMBOL,
                TradeSortDirection.ASC
        );

        assertThat(sorted.items()).extracting(TradeResponse::symbol)
                .containsExactly("AAPL", "MSFT", "TSLA");
    }

    @Test
    void paginatesTradesUsingAccountAndSymbolFilters() {
        Account wealthsimple = new Account();
        wealthsimple.setUserId(USER_ID);
        wealthsimple.setName("Wealthsimple");
        wealthsimple.setDefaultStockFees(BigDecimal.ZERO);
        wealthsimple.setDefaultOptionFees(BigDecimal.ZERO);
        wealthsimple.setDefaultMarginRateUsd(BigDecimal.ZERO);
        wealthsimple.setDefaultMarginRateCad(BigDecimal.ZERO);
        Account savedWealthsimple = accountRepository.save(wealthsimple);

        Account webull = new Account();
        webull.setUserId(USER_ID);
        webull.setName("Webull");
        webull.setDefaultStockFees(BigDecimal.ZERO);
        webull.setDefaultOptionFees(BigDecimal.ZERO);
        webull.setDefaultMarginRateUsd(BigDecimal.ZERO);
        webull.setDefaultMarginRateCad(BigDecimal.ZERO);
        Account savedWebull = accountRepository.save(webull);

        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        savedWealthsimple.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        savedWealthsimple.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 11),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        savedWebull.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 12),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "TSLA",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 13),
                        null
                ),
                USER_ID
        );

        PagedResponse<TradeResponse> selectedAccountAndSymbol = tradeService.listTrades(
                USER_ID,
                0,
                10,
                null,
                null,
                TradeSortField.SYMBOL,
                TradeSortDirection.ASC,
                List.of(savedWealthsimple.getId()),
                false,
                "aap"
        );
        assertThat(selectedAccountAndSymbol.items()).extracting(TradeResponse::symbol)
                .containsExactly("AAPL");
        assertThat(selectedAccountAndSymbol.items().getFirst().accountId())
                .isEqualTo(savedWealthsimple.getId());

        PagedResponse<TradeResponse> selectedAccountAndUnassigned = tradeService.listTrades(
                USER_ID,
                0,
                10,
                null,
                null,
                TradeSortField.SYMBOL,
                TradeSortDirection.ASC,
                List.of(savedWealthsimple.getId()),
                true,
                null
        );
        assertThat(selectedAccountAndUnassigned.items()).extracting(TradeResponse::symbol)
                .containsExactly("AAPL", "MSFT", "TSLA");
    }

    @Test
    void paginatesWithinMonthWhenRequested() {
        tradeService.createTrade(
                new TradeRequest(
                        "JAN",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 1),
                        LocalDate.of(2024, 1, 15),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "MAY-1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "MAY-2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.SHORT,
                        1,
                        new BigDecimal("2"),
                        new BigDecimal("1"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 2),
                        LocalDate.of(2024, 5, 11),
                        null
                ),
                USER_ID
        );

        PagedResponse<TradeResponse> mayOnly = tradeService.listTrades(USER_ID, 0, 5, YearMonth.of(2024, 5));

        assertThat(mayOnly.totalElements()).isEqualTo(2);
        assertThat(mayOnly.items()).extracting(TradeResponse::symbol)
                .containsExactly("MAY-2", "MAY-1");
    }

    @Test
    void paginatesWithinDayWhenRequested() {
        tradeService.createTrade(
                new TradeRequest(
                        "DAY-1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 1),
                        LocalDate.of(2024, 5, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "DAY-2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.SHORT,
                        1,
                        new BigDecimal("2"),
                        new BigDecimal("1"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 2),
                        LocalDate.of(2024, 5, 11),
                        null
                ),
                USER_ID
        );

        PagedResponse<TradeResponse> dayOnly = tradeService.listTrades(
                USER_ID,
                0,
                5,
                null,
                LocalDate.of(2024, 5, 10)
        );

        assertThat(dayOnly.totalElements()).isEqualTo(1);
        assertThat(dayOnly.items()).extracting(TradeResponse::symbol)
                .containsExactly("DAY-1");
    }

    @Test
    void summarizesSpecificMonthOnly() {
        tradeService.createTrade(
                new TradeRequest(
                        "JAN",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1,
                        new BigDecimal("1"),
                        new BigDecimal("3"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 1),
                        LocalDate.of(2024, 1, 15),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.SHORT,
                        1,
                        new BigDecimal("5"),
                        new BigDecimal("4"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 1),
                        LocalDate.of(2024, 2, 10),
                        null
                ),
                USER_ID
        );

        PnlSummaryResponse january = tradeService.summarize(USER_ID, YearMonth.of(2024, 1));
        assertThat(january.totalPnl()).isEqualByComparingTo("2.00");
        assertThat(january.daily()).extracting(bucket -> bucket.period())
                .containsExactly("2024-01-15");

        PnlSummaryResponse february = tradeService.summarize(USER_ID, YearMonth.of(2024, 2));
        assertThat(february.totalPnl()).isEqualByComparingTo("1.00");
        assertThat(february.daily()).extracting(bucket -> bucket.period())
                .containsExactly("2024-02-10");
    }

    @Test
    void aggregateStatsReturnsEmptyForNoTrades() {
        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.totalPnl()).isEqualByComparingTo("0.00");
        assertThat(stats.tradeCount()).isEqualTo(0);
        assertThat(stats.tradedDays()).isEqualTo(0);
        assertThat(stats.bestDay()).isNull();
        assertThat(stats.bestMonth()).isNull();
        assertThat(stats.pnlPercent()).isNull();
    }

    @Test
    void aggregateStatsCalculatesTotalPnlAndCount() {
        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("50.00"),
                        new BigDecimal("55.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 15),
                        LocalDate.of(2024, 2, 15),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.totalPnl()).isEqualByComparingTo("125.00");
        assertThat(stats.tradeCount()).isEqualTo(2);
        assertThat(stats.tradedDays()).isEqualTo(2);
        assertThat(stats.pnlPercent()).isEqualByComparingTo("10.00");
    }

    @Test
    void aggregateStatsConvertsCadToUsd() {
        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "RY",
                        AssetType.STOCK,
                        Currency.CAD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 15),
                        LocalDate.of(2024, 2, 15),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.cadToUsdRate()).isNotNull();
        // 100 USD from AAPL plus 100 CAD from RY at whatever rate the service loaded, which is live in this test.
        BigDecimal expectedTotalPnl = new BigDecimal("100.00")
                .add(new BigDecimal("100.00").multiply(stats.cadToUsdRate()));
        assertThat(stats.totalPnl()).isCloseTo(expectedTotalPnl, within(new BigDecimal("0.01")));
        assertThat(stats.tradeCount()).isEqualTo(2);
    }

    @Test
    void aggregateStatsFindsBestDayAcrossAllTime() {
        tradeService.createTrade(
                new TradeRequest(
                        "T1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("10.00"),
                        new BigDecimal("20.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 15),
                        LocalDate.of(2024, 2, 15),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T3",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("50.00"),
                        new BigDecimal("55.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 3, 20),
                        LocalDate.of(2024, 3, 20),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.bestDay()).isNotNull();
        assertThat(stats.bestDay().period()).isEqualTo("2024-02-15");
        assertThat(stats.bestDay().pnl()).isEqualByComparingTo("100.00");
        assertThat(stats.bestDay().trades()).isEqualTo(1);
    }

    @Test
    void aggregateStatsFindsBestMonthAcrossAllTime() {
        tradeService.createTrade(
                new TradeRequest(
                        "T1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("10.00"),
                        new BigDecimal("20.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2023, 1, 10),
                        LocalDate.of(2023, 1, 10),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2023, 12, 10),
                        LocalDate.of(2023, 12, 10),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T3",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2023, 12, 15),
                        LocalDate.of(2023, 12, 15),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T4",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        15,
                        new BigDecimal("50.00"),
                        new BigDecimal("55.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 20),
                        LocalDate.of(2024, 1, 20),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.bestMonth()).isNotNull();
        assertThat(stats.bestMonth().period()).isEqualTo("2023-12");
        assertThat(stats.bestMonth().pnl()).isEqualByComparingTo("200.00");
        assertThat(stats.bestMonth().trades()).isEqualTo(2);
    }

    @Test
    void aggregateStatsHandlesMultipleTradesOnSameDay() {
        tradeService.createTrade(
                new TradeRequest(
                        "T1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 15),
                        LocalDate.of(2024, 5, 15),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("50.00"),
                        new BigDecimal("60.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 15),
                        LocalDate.of(2024, 5, 15),
                        null
                ),
                USER_ID
        );

        tradeService.createTrade(
                new TradeRequest(
                        "T3",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("20.00"),
                        new BigDecimal("25.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 5, 15),
                        LocalDate.of(2024, 5, 15),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse stats = tradeService.getAggregateStats(USER_ID);

        assertThat(stats.bestDay()).isNotNull();
        assertThat(stats.bestDay().period()).isEqualTo("2024-05-15");
        assertThat(stats.bestDay().pnl()).isEqualByComparingTo("200.00");
        assertThat(stats.bestDay().trades()).isEqualTo(3);
    }

    @Test
    void scopedAggregateStatsUsesOnlyRequestedYear() {
        tradeService.createTrade(
                new TradeRequest(
                        "OLD",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("20.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2023, 12, 15),
                        LocalDate.of(2023, 12, 15),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "NEW",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse scoped = tradeService.getScopedAggregateStats(USER_ID, 2024, null, null);

        assertThat(scoped.year()).isEqualTo(2024);
        assertThat(scoped.totalPnl()).isEqualByComparingTo("100.00");
        assertThat(scoped.tradeCount()).isEqualTo(1);
        assertThat(scoped.tradedDays()).isEqualTo(1);
        assertThat(scoped.bestMonth()).isNotNull();
        assertThat(scoped.bestMonth().period()).isEqualTo("2024-01");
        assertThat(scoped.month()).isEqualTo("2024-01");
        assertThat(scoped.bestDay()).isNotNull();
        assertThat(scoped.bestDay().period()).isEqualTo("2024-01-10");
    }

    @Test
    void taxablePnlExcludesTaxFreeAccountsButIncludesUnassignedTrades() {
        Account taxableAccount = createAccount("Interactive Brokers");
        Account taxFreeAccount = createAccount("Questrade TFSA");
        taxFreeAccount.setTaxFree(true);
        accountRepository.save(taxFreeAccount);

        tradeService.createTrade(
                new TradeRequest(
                        "TAXABLE",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("20.00"),
                        BigDecimal.ZERO,
                        taxableAccount.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "SHELTERED",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("40.00"),
                        BigDecimal.ZERO,
                        taxFreeAccount.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 11),
                        LocalDate.of(2024, 1, 11),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "UNASSIGNED",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("15.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 12),
                        LocalDate.of(2024, 1, 12),
                        null
                ),
                USER_ID
        );

        assertThat(tradeService.getTaxablePnl(USER_ID, 2024).totalPnl())
                .isEqualByComparingTo("150.00");
    }

    @Test
    void scopedAggregateStatsDefaultsToMostRecentTradeYear() {
        tradeService.createTrade(
                new TradeRequest(
                        "OLD",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("10.00"),
                        new BigDecimal("20.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2022, 6, 10),
                        LocalDate.of(2022, 6, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "NEW-1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("105.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "NEW-2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("20.00"),
                        new BigDecimal("27.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 3, 5),
                        LocalDate.of(2024, 3, 5),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse scoped = tradeService.getScopedAggregateStats(USER_ID, null, null, null);

        assertThat(scoped.year()).isEqualTo(2024);
        assertThat(scoped.totalPnl()).isEqualByComparingTo("120.00");
        assertThat(scoped.tradeCount()).isEqualTo(2);
        assertThat(scoped.tradedDays()).isEqualTo(2);
        assertThat(scoped.bestMonth()).isNotNull();
        assertThat(scoped.bestMonth().period()).isEqualTo("2024-03");
        assertThat(scoped.month()).isEqualTo("2024-03");
        assertThat(scoped.bestDay()).isNotNull();
        assertThat(scoped.bestDay().period()).isEqualTo("2024-03-05");
    }

    @Test
    void scopedAggregateStatsUsesRequestedMonthForBestDay() {
        tradeService.createTrade(
                new TradeRequest(
                        "JAN",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("106.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 5),
                        LocalDate.of(2024, 2, 5),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("20.00"),
                        new BigDecimal("27.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 20),
                        LocalDate.of(2024, 2, 20),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse scoped = tradeService.getScopedAggregateStats(USER_ID, 2024, YearMonth.of(2024, 2), null);

        assertThat(scoped.year()).isEqualTo(2024);
        assertThat(scoped.month()).isEqualTo("2024-02");
        assertThat(scoped.bestDay()).isNotNull();
        assertThat(scoped.bestDay().period()).isEqualTo("2024-02-05");
        assertThat(scoped.bestDay().pnl()).isEqualByComparingTo("60.00");
    }

    @Test
    void scopedAggregateStatsUsesRequestedDayWhenProvided() {
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-1",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("106.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 5),
                        LocalDate.of(2024, 2, 5),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-2",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("20.00"),
                        new BigDecimal("27.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 20),
                        LocalDate.of(2024, 2, 20),
                        null
                ),
                USER_ID
        );

        AggregateStatsResponse scoped = tradeService.getScopedAggregateStats(
                USER_ID,
                null,
                null,
                LocalDate.of(2024, 2, 20)
        );

        assertThat(scoped.year()).isEqualTo(2024);
        assertThat(scoped.month()).isEqualTo("2024-02");
        assertThat(scoped.day()).isEqualTo("2024-02-20");
        assertThat(scoped.bestDay()).isNotNull();
        assertThat(scoped.bestDay().period()).isEqualTo("2024-02-20");
        assertThat(scoped.bestDay().pnl()).isEqualByComparingTo("35.00");
    }

    @Test
    void accountStatsGroupsTradesByAccountForRequestedYear() {
        Account account = createAccount("Wealthsimple");
        tradeService.createTrade(
                new TradeRequest(
                        "AAPL",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("110.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "MSFT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("50.00"),
                        new BigDecimal("55.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 12),
                        LocalDate.of(2024, 2, 12),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "OLD",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("1.00"),
                        new BigDecimal("2.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2023, 12, 1),
                        LocalDate.of(2023, 12, 1),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "NEXT",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("1.00"),
                        new BigDecimal("2.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2025, 1, 1),
                        LocalDate.of(2025, 1, 1),
                        null
                ),
                USER_ID
        );

        List<AccountStatsResponse> stats = tradeService.getAccountStats(USER_ID, 2024);

        assertThat(stats).hasSize(1);
        AccountStatsResponse accountStats = stats.get(0);
        assertThat(accountStats.accountId()).isEqualTo(account.getId());
        assertThat(accountStats.accountName()).isEqualTo("Wealthsimple");
        assertThat(accountStats.totalPnl()).isEqualByComparingTo("150.00");
        assertThat(accountStats.monthlyAveragePnl()).isEqualByComparingTo("75.00");
        assertThat(accountStats.tradedDayAveragePnl()).isEqualByComparingTo("75.00");
        assertThat(accountStats.averageTradePnl()).isEqualByComparingTo("75.00");
        assertThat(accountStats.tradeCount()).isEqualTo(2);
        assertThat(accountStats.tradedDays()).isEqualTo(2);
        assertThat(accountStats.activeMonths()).isEqualTo(2);
        assertThat(accountStats.year()).isEqualTo(2024);
    }

    @Test
    void tradeCountStatsReturnsScopedCounts() {
        tradeService.createTrade(
                new TradeRequest(
                        "JAN",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("101.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 1, 10),
                        LocalDate.of(2024, 1, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-A",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("101.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 20),
                        LocalDate.of(2024, 2, 20),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "FEB-B",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        5,
                        new BigDecimal("100.00"),
                        new BigDecimal("101.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 2, 20),
                        LocalDate.of(2024, 2, 20),
                        null
                ),
                USER_ID
        );

        TradeCountStatsResponse stats = tradeService.getTradeCountStats(
                USER_ID,
                2024,
                YearMonth.of(2024, 2),
                LocalDate.of(2024, 2, 20),
                null,
                false
        );

        assertThat(stats.accountId()).isNull();
        assertThat(stats.accountName()).isEqualTo("All accounts");
        assertThat(stats.yearTradeCount()).isEqualTo(3);
        assertThat(stats.monthTradeCount()).isEqualTo(2);
        assertThat(stats.dayTradeCount()).isEqualTo(2);
        assertThat(stats.yearTradedDays()).isEqualTo(2);
        assertThat(stats.averageTradesPerTradedDay()).isEqualByComparingTo("1.50");
        assertThat(stats.year()).isEqualTo(2024);
        assertThat(stats.month()).isEqualTo("2024-02");
        assertThat(stats.day()).isEqualTo(LocalDate.of(2024, 2, 20));
    }

    @Test
    void tradeCountStatsCanFilterByAccount() {
        Account account = createAccount("Wealthsimple");
        tradeService.createTrade(
                new TradeRequest(
                        "ACC",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("101.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 4, 10),
                        LocalDate.of(2024, 4, 10),
                        null
                ),
                USER_ID
        );
        tradeService.createTrade(
                new TradeRequest(
                        "OTHER",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        10,
                        new BigDecimal("100.00"),
                        new BigDecimal("101.00"),
                        BigDecimal.ZERO,
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 4, 10),
                        LocalDate.of(2024, 4, 10),
                        null
                ),
                USER_ID
        );

        TradeCountStatsResponse stats = tradeService.getTradeCountStats(
                USER_ID,
                2024,
                YearMonth.of(2024, 4),
                LocalDate.of(2024, 4, 10),
                account.getId(),
                false
        );

        assertThat(stats.accountId()).isEqualTo(account.getId());
        assertThat(stats.accountName()).isEqualTo("Wealthsimple");
        assertThat(stats.yearTradeCount()).isEqualTo(1);
        assertThat(stats.monthTradeCount()).isEqualTo(1);
        assertThat(stats.dayTradeCount()).isEqualTo(1);
    }

    @Test
    void inferredAccountTradeCountsExpandQuantityIncreaseEditsIntoBuySellCounts() {
        Account account = createAccount("Interactive Brokers");
        TradeResponse created = tradeService.createTrade(
                new TradeRequest(
                        "NVDA",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        1000,
                        new BigDecimal("5.00"),
                        new BigDecimal("6.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 3, 15),
                        LocalDate.of(2024, 3, 15),
                        null
                ),
                USER_ID
        );
        tradeService.updateTrade(
                created.id(),
                new TradeRequest(
                        "NVDA",
                        AssetType.STOCK,
                        Currency.USD,
                        TradeDirection.LONG,
                        2000,
                        new BigDecimal("4.50"),
                        new BigDecimal("6.00"),
                        BigDecimal.ZERO,
                        account.getId(),
                        null,
                        null,
                        null,
                        LocalDate.of(2024, 3, 15),
                        LocalDate.of(2024, 3, 15),
                        null
                ),
                USER_ID
        );

        List<InferredAccountTradeCountsResponse> counts = tradeService.getInferredAccountTradeCounts(
                USER_ID,
                2024,
                YearMonth.of(2024, 3),
                LocalDate.of(2024, 3, 15)
        );

        assertThat(counts).hasSize(1);
        InferredAccountTradeCountsResponse accountCounts = counts.get(0);
        assertThat(accountCounts.accountId()).isEqualTo(account.getId());
        assertThat(accountCounts.accountName()).isEqualTo("Interactive Brokers");
        assertThat(accountCounts.recordedTradeCount()).isEqualTo(1);
        assertThat(accountCounts.inferredBuyCount()).isEqualTo(2);
        assertThat(accountCounts.inferredSellCount()).isEqualTo(1);
        assertThat(accountCounts.inferredTotalCount()).isEqualTo(3);
        assertThat(accountCounts.monthInferredTotalCount()).isEqualTo(3);
        assertThat(accountCounts.dayInferredTotalCount()).isEqualTo(3);
        assertThat(accountCounts.inferredAddCount()).isEqualTo(1);
        assertThat(accountCounts.monthInferredAddCount()).isEqualTo(1);
        assertThat(accountCounts.dayInferredAddCount()).isEqualTo(1);
        assertThat(accountCounts.inferredAddedQuantity()).isEqualByComparingTo("1000");
        assertThat(accountCounts.averageInferredAddPrice()).isEqualByComparingTo("4.0000");
        assertThat(accountCounts.year()).isEqualTo(2024);
        assertThat(accountCounts.month()).isEqualTo("2024-03");
        assertThat(accountCounts.day()).isEqualTo(LocalDate.of(2024, 3, 15));
    }

    private Account createAccount(String name) {
        Account account = new Account();
        account.setUserId(USER_ID);
        account.setName(name);
        account.setDefaultStockFees(BigDecimal.ZERO);
        account.setDefaultOptionFees(BigDecimal.ZERO);
        account.setDefaultMarginRateUsd(BigDecimal.ZERO);
        account.setDefaultMarginRateCad(BigDecimal.ZERO);
        return accountRepository.save(account);
    }
}
