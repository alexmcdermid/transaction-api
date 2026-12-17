package com.transactionapi.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.transactionapi.constants.ApiPaths;
import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.OptionType;
import com.transactionapi.constants.TaxReportExportType;
import com.transactionapi.constants.TaxYearPassStatus;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.dto.TradeRequest;
import com.transactionapi.dto.TradeResponse;
import com.transactionapi.model.Account;
import com.transactionapi.model.TaxYearPass;
import com.transactionapi.model.User;
import com.transactionapi.repository.AccountRepository;
import com.transactionapi.repository.TaxYearPassRepository;
import com.transactionapi.repository.TradeRepository;
import com.transactionapi.service.TradeService;
import com.transactionapi.service.UserService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.Year;
import java.util.List;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = "app.security.admin-emails="
        + TaxReportsControllerTest.ADMIN + "," + TaxReportsControllerTest.OTHER_ADMIN)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaxReportsControllerTest {

    static final String ADMIN = "tax-reports-admin@example.com";
    static final String OTHER_ADMIN = "tax-reports-other-admin@example.com";
    private static final String NOT_ADMIN = "tax-reports-not-admin@example.com";
    private static final int TAX_YEAR = 2025;
    private static final String YEAR_FILTER = "{\"taxYear\":" + TAX_YEAR + "}";
    private static final String PASS_REQUIRED = "Tax year pass required for " + TAX_YEAR;
    private static final String ALL_YEARS_NEEDS_A_YEAR = "Choose a tax year: a tax year pass unlocks one year at a time";
    private static final String TRADE_LEDGER_EXPORT = "{\"reportType\":\"TRADE_LEDGER\",\"filters\":" + YEAR_FILTER + "}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TradeService tradeService;

    @Autowired
    private TradeRepository tradeRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private TaxYearPassRepository taxYearPassRepository;

    @Autowired
    private UserService userService;

    @BeforeEach
    void clearReportUsers() {
        for (String authId : List.of(ADMIN, OTHER_ADMIN, NOT_ADMIN)) {
            tradeRepository.deleteAll(tradeRepository.findAllForUser(authId));
            accountRepository.deleteAll(accountRepository.findByUserIdOrderByCreatedAtDesc(authId));
            User user = userService.getOrCreateUser(authId, authId);
            taxYearPassRepository.deleteAll(taxYearPassRepository.findByUserIdOrderByTaxYearDescCreatedAtDesc(user.getId()));
        }
    }

    @Test
    void usersWithoutAPassReadTheOverviewButNotReports() throws Exception {
        recordWin(NOT_ADMIN, "AAPL", null, LocalDate.of(TAX_YEAR, 4, 1));

        mockMvc.perform(get(ApiPaths.REPORTS_TAX_YEARS).header("X-User-Id", NOT_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allYearsUnlocked").value(false))
                .andExpect(jsonPath("$.years[1].taxYear").value(TAX_YEAR))
                .andExpect(jsonPath("$.years[1].symbols[0]").value("AAPL"))
                .andExpect(jsonPath("$.years[1].passStatus").value(nullValue()))
                .andExpect(jsonPath("$.years[1].unlocked").value(false));
        postSummary(NOT_ADMIN, YEAR_FILTER)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(PASS_REQUIRED));
        postExport(NOT_ADMIN, TRADE_LEDGER_EXPORT)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(PASS_REQUIRED));
    }

    @Test
    void aPaidPassUnlocksOnlyItsOwnYear() throws Exception {
        recordWin(NOT_ADMIN, "AAPL", null, LocalDate.of(TAX_YEAR, 4, 1));
        recordWin(NOT_ADMIN, "AAPL", null, LocalDate.of(TAX_YEAR - 1, 4, 1));
        grantPass(NOT_ADMIN, TAX_YEAR, TaxYearPassStatus.PAID);

        mockMvc.perform(get(ApiPaths.REPORTS_TAX_YEARS).header("X-User-Id", NOT_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.years[1].passStatus").value("PAID"))
                .andExpect(jsonPath("$.years[1].unlocked").value(true))
                .andExpect(jsonPath("$.years[2].unlocked").value(false));
        postSummary(NOT_ADMIN, YEAR_FILTER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(1));
        postExport(NOT_ADMIN, "{\"reportType\":\"PDF_REPORT\",\"filters\":" + YEAR_FILTER + "}")
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf"));
        postSummary(NOT_ADMIN, "{\"taxYear\":" + (TAX_YEAR - 1) + "}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Tax year pass required for " + (TAX_YEAR - 1)));
        for (String allYears : new String[] {null, "{}"}) {
            postSummary(NOT_ADMIN, allYears)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(ALL_YEARS_NEEDS_A_YEAR));
        }
        postExport(NOT_ADMIN, "{\"reportType\":\"TRADE_LEDGER\"}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ALL_YEARS_NEEDS_A_YEAR));
    }

    @ParameterizedTest
    @EnumSource(value = TaxYearPassStatus.class, names = {"PENDING", "PROCESSING", "FAILED", "REFUNDED"})
    void passesThatAreNotPaidDoNotUnlockReports(TaxYearPassStatus status) throws Exception {
        grantPass(NOT_ADMIN, TAX_YEAR, status);

        postSummary(NOT_ADMIN, YEAR_FILTER)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(PASS_REQUIRED));
        postExport(NOT_ADMIN, TRADE_LEDGER_EXPORT)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(PASS_REQUIRED));
    }

    @Test
    void adminsReadEveryYearWithoutAPass() throws Exception {
        recordWin(ADMIN, "AAPL", null, LocalDate.of(TAX_YEAR, 4, 1));

        mockMvc.perform(get(ApiPaths.REPORTS_TAX_YEARS).header("X-User-Id", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allYearsUnlocked").value(true))
                .andExpect(jsonPath("$.years[0].unlocked").value(true))
                .andExpect(jsonPath("$.years[1].unlocked").value(true))
                .andExpect(jsonPath("$.years[1].passStatus").value(nullValue()));
        postSummary(ADMIN, YEAR_FILTER).andExpect(status().isOk());
    }

    @Test
    void thePassIsCheckedBeforeAccountOwnership() throws Exception {
        UUID foreignAccount = createAccount(OTHER_ADMIN, "Stranger", false);

        postSummary(NOT_ADMIN, "{\"taxYear\":" + TAX_YEAR + ",\"accountIds\":[\"" + foreignAccount + "\"]}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(PASS_REQUIRED));
    }

    @Test
    void overviewListsTradeYearsPlusTheCurrentYearWithEachYearsSymbols() throws Exception {
        int currentTaxYear = Year.now().getValue();
        recordWin(ADMIN, "MSFT", null, LocalDate.of(2023, 3, 1));
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2023, 9, 1));
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2023, 10, 1));
        recordWin(ADMIN, "NVDA", null, LocalDate.of(2024, 5, 1));
        recordWin(OTHER_ADMIN, "TSLA", null, LocalDate.of(2022, 5, 1));

        mockMvc.perform(get(ApiPaths.REPORTS_TAX_YEARS).header("X-User-Id", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentTaxYear").value(currentTaxYear))
                .andExpect(jsonPath("$.years.length()").value(3))
                .andExpect(jsonPath("$.years[0].taxYear").value(currentTaxYear))
                .andExpect(jsonPath("$.years[0].closedTradeCount").value(0))
                .andExpect(jsonPath("$.years[0].symbols.length()").value(0))
                .andExpect(jsonPath("$.years[1].taxYear").value(2024))
                .andExpect(jsonPath("$.years[1].closedTradeCount").value(1))
                .andExpect(jsonPath("$.years[1].symbols[0]").value("NVDA"))
                .andExpect(jsonPath("$.years[2].taxYear").value(2023))
                .andExpect(jsonPath("$.years[2].closedTradeCount").value(3))
                .andExpect(jsonPath("$.years[2].symbols.length()").value(2))
                .andExpect(jsonPath("$.years[2].symbols[0]").value("AAPL"))
                .andExpect(jsonPath("$.years[2].symbols[1]").value("MSFT"));
    }

    @Test
    void overviewWithoutTradesListsOnlyTheCurrentYear() throws Exception {
        mockMvc.perform(get(ApiPaths.REPORTS_TAX_YEARS).header("X-User-Id", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.years.length()").value(1))
                .andExpect(jsonPath("$.years[0].taxYear").value(Year.now().getValue()))
                .andExpect(jsonPath("$.years[0].closedTradeCount").value(0));
    }

    @Test
    void summaryTotalsOneTaxYearPerCurrency() throws Exception {
        recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "100.00", "110.00", null,
                LocalDate.of(2025, 1, 3), LocalDate.of(2025, 1, 3));
        recordStock(ADMIN, "SHOP", Currency.CAD, TradeDirection.LONG, "50.00", "45.00", null,
                LocalDate.of(2025, 12, 30), LocalDate.of(2025, 12, 30));
        recordWin(ADMIN, "MSFT", null, LocalDate.of(2024, 6, 1));

        postSummary(ADMIN, YEAR_FILTER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taxYear").value(TAX_YEAR))
                .andExpect(jsonPath("$.tradeCount").value(2))
                .andExpect(jsonPath("$.firstClosedOn").value("2025-01-03"))
                .andExpect(jsonPath("$.lastClosedOn").value("2025-12-30"))
                .andExpect(jsonPath("$.repurchaseFlagCount").value(0))
                .andExpect(jsonPath("$.totals.length()").value(2))
                .andExpect(jsonPath("$.totals[0].key").value("ALL"))
                .andExpect(jsonPath("$.totals[0].label").value("All trades"))
                .andExpect(jsonPath("$.totals[0].currency").value("CAD"))
                .andExpect(jsonPath("$.totals[0].taxFree").value(nullValue()))
                .andExpect(jsonPath("$.totals[0].losingTrades").value(1))
                .andExpect(jsonPath("$.totals[0].losses").value(-50.0))
                .andExpect(jsonPath("$.totals[0].netRealizedPnl").value(-50.0))
                .andExpect(jsonPath("$.totals[1].currency").value("USD"))
                .andExpect(jsonPath("$.totals[1].winningTrades").value(1))
                .andExpect(jsonPath("$.totals[1].gains").value(100.0))
                .andExpect(jsonPath("$.years.length()").value(2))
                .andExpect(jsonPath("$.years[0].key").value("2025"))
                .andExpect(jsonPath("$.months[0].key").value("2025-01"))
                .andExpect(jsonPath("$.months[1].key").value("2025-12"))
                .andExpect(jsonPath("$.accounts[0].key").value("UNASSIGNED"))
                .andExpect(jsonPath("$.accounts[0].taxFree").value(false))
                .andExpect(jsonPath("$.symbols[0].key").value("AAPL"))
                .andExpect(jsonPath("$.positions.length()").value(2))
                .andExpect(jsonPath("$.positions[0].symbol").value("AAPL"))
                .andExpect(jsonPath("$.positions[0].instrument").value("STOCK"))
                .andExpect(jsonPath("$.positions[0].direction").value("LONG"))
                .andExpect(jsonPath("$.positions[0].quantity").value(10))
                .andExpect(jsonPath("$.positions[0].averageBuyPrice").value(100.0))
                .andExpect(jsonPath("$.positions[0].averageSellPrice").value(110.0))
                .andExpect(jsonPath("$.positions[0].averageNetPnlPerUnit").value(10.0))
                .andExpect(jsonPath("$.assetTypes[0].label").value("Stocks"))
                .andExpect(jsonPath("$.taxTreatment[0].key").value("TAXABLE"))
                .andExpect(jsonPath("$.marginInterestAccrued.length()").value(0));
    }

    @Test
    void summaryWithoutAYearCoversEveryYear() throws Exception {
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2023, 2, 1));
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2025, 2, 1));
        recordWin(ADMIN, "MSFT", null, LocalDate.of(2025, 3, 1));

        for (String noYear : new String[] {null, "{}", "{\"taxYear\":null}"}) {
            postSummary(ADMIN, noYear)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.taxYear").value(nullValue()))
                    .andExpect(jsonPath("$.tradeCount").value(3))
                    .andExpect(jsonPath("$.firstClosedOn").value("2023-02-01"))
                    .andExpect(jsonPath("$.years.length()").value(2))
                    .andExpect(jsonPath("$.years[0].key").value("2023"))
                    .andExpect(jsonPath("$.years[0].tradeCount").value(1))
                    .andExpect(jsonPath("$.years[1].key").value("2025"))
                    .andExpect(jsonPath("$.years[1].tradeCount").value(2));
        }
        assertThat(parseCsv(exportCsv(ADMIN, "{\"reportType\":\"TRADE_LEDGER\"}"))).hasSize(3);
    }

    @Test
    void taxYearsOutsideTheSupportedRangeAreBadRequests() throws Exception {
        int currentTaxYear = Year.now().getValue();
        String expectedMessage = "Tax year must be between 2000 and " + currentTaxYear;

        for (int taxYear : List.of(1999, currentTaxYear + 1)) {
            postSummary(ADMIN, "{\"taxYear\":" + taxYear + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(expectedMessage));
            // Before the pass check, so a user without a pass also learns the year is invalid.
            postSummary(NOT_ADMIN, "{\"taxYear\":" + taxYear + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(expectedMessage));
            postExport(ADMIN, "{\"reportType\":\"TRADE_LEDGER\",\"filters\":{\"taxYear\":" + taxYear + "}}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(expectedMessage));
        }
    }

    @Test
    void unknownOrMissingReportTypeIsABadRequest() throws Exception {
        postExport(ADMIN, "{\"reportType\":\"TAX_SLIP\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Report Type has an invalid value"));
        postExport(ADMIN, "{\"includeNotes\":true}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Report Type must not be null"));
    }

    @Test
    void oversizedFiltersAreBadRequests() throws Exception {
        postSummary(ADMIN, "{\"symbols\":[\"ABCDEFGHIJKLM\"]}")
                .andExpect(status().isBadRequest());
        postExport(ADMIN, "{\"reportType\":\"TRADE_LEDGER\",\"filters\":{\"symbols\":[\"ABCDEFGHIJKLM\"]}}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void accountIdsMustAllBelongToTheCaller() throws Exception {
        UUID ownAccount = createAccount(ADMIN, "IBKR", false);
        UUID foreignAccount = createAccount(OTHER_ADMIN, "Stranger", false);
        String foreignFilters = "{\"accountIds\":[\"" + ownAccount + "\",\"" + foreignAccount + "\"]}";
        String unknownFilters = "{\"accountIds\":[\"" + UUID.randomUUID() + "\"]}";

        postSummary(ADMIN, foreignFilters)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Account access denied"));
        postSummary(ADMIN, unknownFilters)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Account access denied"));
        postExport(ADMIN, "{\"reportType\":\"DISPOSITIONS\",\"filters\":" + foreignFilters + "}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Account access denied"));
    }

    @ParameterizedTest
    @EnumSource(TaxReportExportType.class)
    void exportsDownloadAsUncachedCsvAttachments(TaxReportExportType reportType) throws Exception {
        recordWin(ADMIN, "AAPL", null, LocalDate.of(TAX_YEAR, 4, 1));

        boolean pdf = reportType == TaxReportExportType.PDF_REPORT;
        byte[] body = postExport(ADMIN, "{\"reportType\":\"" + reportType.name() + "\",\"filters\":" + YEAR_FILTER + "}")
                .andExpect(status().isOk())
                .andExpect(content().contentType(pdf ? "application/pdf" : "text/csv;charset=UTF-8"))
                .andExpect(header().stringValues(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"tradelog-2025-" + reportType.slug() + (pdf ? ".pdf" : ".csv") + "\""
                ))
                .andExpect(header().stringValues("X-Content-Type-Options", "nosniff"))
                .andExpect(header().stringValues(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        String expectedStart = switch (reportType) {
            case TRADE_LEDGER -> "trade_id,account_id,account_name,";
            case DISPOSITIONS -> "trade_id,description,symbol,";
            case ANNUAL_SUMMARY -> "section,key,label,";
            case POSITION_SUMMARY -> "symbol,instrument,direction,";
            case REPURCHASE_REVIEW -> "loss_trade_id,symbol,loss_closed_on,";
            case PDF_REPORT -> "%PDF-";
        };
        assertThat(new String(body, StandardCharsets.UTF_8)).startsWith(expectedStart);
    }

    @Test
    void exportsStillReturnCsvWhenTheClientAcceptsJson() throws Exception {
        mockMvc.perform(post(ApiPaths.REPORTS_EXPORTS)
                        .header("X-User-Id", ADMIN)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(TRADE_LEDGER_EXPORT))
                .andExpect(status().isOk())
                .andExpect(content().contentType("text/csv;charset=UTF-8"));
    }

    @Test
    void reportsNeverIncludeAnotherUsersTrades() throws Exception {
        TradeResponse ownLoss = recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "110.00", "100.00", null,
                LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 15));
        TradeResponse otherLoss = recordStock(OTHER_ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "110.00", "100.00",
                null, LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 15));
        TradeResponse otherRebuy = recordStock(OTHER_ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "100.00", "105.00",
                null, LocalDate.of(2025, 6, 16), LocalDate.of(2025, 6, 20));

        List<CSVRecord> ledger = parseCsv(exportCsv(ADMIN, TRADE_LEDGER_EXPORT));
        List<CSVRecord> review = parseCsv(exportCsv(ADMIN, "{\"reportType\":\"REPURCHASE_REVIEW\"}"));

        assertThat(ledger).extracting(record -> record.get("trade_id")).containsExactly(ownLoss.id().toString());
        assertThat(review).isEmpty();
        postSummary(ADMIN, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(1))
                .andExpect(jsonPath("$.repurchaseFlagCount").value(0));
        assertThat(parseCsv(exportCsv(OTHER_ADMIN, "{\"reportType\":\"REPURCHASE_REVIEW\"}")))
                .extracting(record -> record.get("loss_trade_id"), record -> record.get("match_trade_id"))
                .containsExactly(tuple(otherLoss.id().toString(), otherRebuy.id().toString()));
    }

    @Test
    void accountSelectionWorksLikeTheTradeList() throws Exception {
        UUID ibkr = createAccount(ADMIN, "IBKR", false);
        UUID tfsa = createAccount(ADMIN, "TFSA", true);
        recordWin(ADMIN, "AAPL", ibkr, LocalDate.of(2025, 2, 1));
        recordWin(ADMIN, "AAPL", tfsa, LocalDate.of(2025, 2, 2));
        TradeResponse unassigned = recordWin(ADMIN, "MSFT", null, LocalDate.of(2025, 2, 3));

        assertSummaryTradeCount("{}", 3);
        assertSummaryTradeCount("{\"accountIds\":[],\"includeUnassigned\":false}", 3);
        assertSummaryTradeCount("{\"accountIds\":[\"" + ibkr + "\"]}", 1);
        assertSummaryTradeCount("{\"accountIds\":[\"" + ibkr + "\",\"" + tfsa + "\"]}", 2);
        assertSummaryTradeCount("{\"accountIds\":[\"" + ibkr + "\"],\"includeUnassigned\":true}", 2);
        assertSummaryTradeCount("{\"includeUnassigned\":true}", 1);

        List<CSVRecord> unassignedOnly = parseCsv(exportCsv(ADMIN,
                "{\"reportType\":\"TRADE_LEDGER\",\"filters\":{\"includeUnassigned\":true}}"));
        assertThat(unassignedOnly).extracting(record -> record.get("trade_id"))
                .containsExactly(unassigned.id().toString());
    }

    @Test
    void exportsCanMixYearAccountsAndSymbolsAndNameTheFileAfterThem() throws Exception {
        UUID ibkr = createAccount(ADMIN, "IBKR Margin", false);
        UUID tfsa = createAccount(ADMIN, "TFSA", true);
        TradeResponse ibkrApple2025 = recordWin(ADMIN, "AAPL", ibkr, LocalDate.of(2025, 2, 1));
        TradeResponse ibkrApple2024 = recordWin(ADMIN, "AAPL", ibkr, LocalDate.of(2024, 2, 1));
        recordWin(ADMIN, "MSFT", ibkr, LocalDate.of(2025, 2, 2));
        recordWin(ADMIN, "AAPL", tfsa, LocalDate.of(2025, 2, 3));
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2025, 2, 4));
        String ibkrApple = "\"accountIds\":[\"" + ibkr + "\"],\"symbols\":[\"aapl\"]";

        assertThat(exportedTradeIds("{\"taxYear\":2025," + ibkrApple + "}"))
                .containsExactly(ibkrApple2025.id().toString());
        assertThat(exportedTradeIds("{" + ibkrApple + "}"))
                .containsExactly(ibkrApple2024.id().toString(), ibkrApple2025.id().toString());
        assertThat(exportedTradeIds("{\"symbols\":[\"AAPL\"]}")).hasSize(4);
        assertThat(exportedTradeIds("{\"accountIds\":[\"" + ibkr + "\"]}")).hasSize(3);

        assertExportFilename("{\"taxYear\":2025," + ibkrApple + "}", "tradelog-2025-trade-ledger-ibkr-margin-AAPL.csv");
        assertExportFilename("{" + ibkrApple + "}", "tradelog-all-years-trade-ledger-ibkr-margin-AAPL.csv");
        assertExportFilename("{}", "tradelog-all-years-trade-ledger.csv");
        postExport(ADMIN, "{\"reportType\":\"PDF_REPORT\",\"filters\":{\"taxYear\":2025," + ibkrApple + "}}")
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"tradelog-2025-report-ibkr-margin-AAPL.pdf\""
                ));
    }

    @Test
    void filtersNarrowBySymbolAssetTypeCurrencyAndDirection() throws Exception {
        recordWin(ADMIN, "AAPL", null, LocalDate.of(2025, 3, 3));
        recordStock(ADMIN, "SHOP", Currency.CAD, TradeDirection.SHORT, "80.00", "75.00", null,
                LocalDate.of(2025, 3, 4), LocalDate.of(2025, 3, 4));
        tradeService.createTrade(new TradeRequest(
                "AAPL", AssetType.OPTION, Currency.USD, TradeDirection.LONG, new BigDecimal("1"),
                new BigDecimal("2.00"), new BigDecimal("2.50"), BigDecimal.ZERO, BigDecimal.ZERO, null,
                OptionType.CALL, new BigDecimal("150"), LocalDate.of(2025, 3, 21),
                LocalDate.of(2025, 3, 5), LocalDate.of(2025, 3, 5), null
        ), ADMIN);

        assertSummaryTradeCount("{\"symbols\":[\" aapl \"]}", 2);
        assertSummaryTradeCount("{\"assetTypes\":[\"OPTION\"]}", 1);
        assertSummaryTradeCount("{\"currencies\":[\"CAD\"]}", 1);
        assertSummaryTradeCount("{\"directions\":[\"SHORT\"]}", 1);
        assertSummaryTradeCount("{\"symbols\":[\"AAPL\"],\"assetTypes\":[\"STOCK\"]}", 1);
        assertSummaryTradeCount("{\"symbols\":[],\"assetTypes\":[],\"currencies\":[],\"directions\":[]}", 3);
    }

    @Test
    void repurchaseReviewMatchesAcrossTheYearBoundaryInAnyAccountIgnoringFilters() throws Exception {
        UUID ibkr = createAccount(ADMIN, "IBKR", false);
        UUID tfsa = createAccount(ADMIN, "TFSA", true);
        TradeResponse decemberLoss = recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "110.00", "100.00",
                ibkr, LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 20));
        TradeResponse januaryRebuy = recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "100.00", "104.00",
                tfsa, LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 15));
        recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "100.00", "104.00", tfsa,
                LocalDate.of(2026, 1, 20), LocalDate.of(2026, 1, 25));
        String ibkrIn2025 = "{\"taxYear\":2025,\"accountIds\":[\"" + ibkr + "\"]}";

        postSummary(ADMIN, ibkrIn2025)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(1))
                .andExpect(jsonPath("$.repurchaseFlagCount").value(1));
        List<CSVRecord> review = parseCsv(exportCsv(ADMIN,
                "{\"reportType\":\"REPURCHASE_REVIEW\",\"filters\":" + ibkrIn2025 + "}"));

        assertThat(review).singleElement().satisfies(record -> {
            assertThat(record.get("loss_trade_id")).isEqualTo(decemberLoss.id().toString());
            assertThat(record.get("loss_amount")).isEqualTo("-100.00");
            assertThat(record.get("loss_account_name")).isEqualTo("IBKR");
            assertThat(record.get("match_trade_id")).isEqualTo(januaryRebuy.id().toString());
            assertThat(record.get("match_opened_on")).isEqualTo("2026-01-10");
            assertThat(record.get("match_account_name")).isEqualTo("TFSA");
            assertThat(record.get("match_account_tax_free")).isEqualTo("true");
            assertThat(record.get("days_from_loss")).isEqualTo("21");
            assertThat(record.get("possible_same_position")).isEqualTo("false");
        });
    }

    @Test
    void allYearsRepurchaseReviewFindsMatchesForLossesInEveryYear() throws Exception {
        TradeResponse loss2023 = recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "110.00", "100.00",
                null, LocalDate.of(2023, 3, 1), LocalDate.of(2023, 3, 10));
        TradeResponse rebuy2023 = recordStock(ADMIN, "AAPL", Currency.USD, TradeDirection.LONG, "100.00", "104.00",
                null, LocalDate.of(2023, 3, 20), LocalDate.of(2023, 3, 25));
        TradeResponse loss2025 = recordStock(ADMIN, "MSFT", Currency.USD, TradeDirection.LONG, "110.00", "100.00",
                null, LocalDate.of(2025, 9, 1), LocalDate.of(2025, 9, 10));
        TradeResponse rebuy2025 = recordStock(ADMIN, "MSFT", Currency.USD, TradeDirection.LONG, "100.00", "104.00",
                null, LocalDate.of(2025, 8, 25), LocalDate.of(2025, 9, 30));

        assertThat(parseCsv(exportCsv(ADMIN, "{\"reportType\":\"REPURCHASE_REVIEW\"}")))
                .extracting(record -> record.get("loss_trade_id"), record -> record.get("match_trade_id"))
                .containsExactly(
                        tuple(loss2023.id().toString(), rebuy2023.id().toString()),
                        tuple(loss2025.id().toString(), rebuy2025.id().toString())
                );
        postSummary(ADMIN, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repurchaseFlagCount").value(2));
    }

    @Test
    void marginInterestAccruedFollowsTheDaysHeldInEachTaxYear() throws Exception {
        // 1000 notional at 36.5% accrues 1.00 a day: 10 days in 2024, 10 in 2025.
        tradeService.createTrade(new TradeRequest(
                "MSFT", AssetType.STOCK, Currency.USD, TradeDirection.LONG, new BigDecimal("10"),
                new BigDecimal("100.00"), new BigDecimal("110.00"), BigDecimal.ZERO, new BigDecimal("36.50"), null,
                null, null, null, LocalDate.of(2024, 12, 22), LocalDate.of(2025, 1, 11), null
        ), ADMIN);

        postSummary(ADMIN, "{\"taxYear\":2024}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(0))
                .andExpect(jsonPath("$.marginInterestAccrued[0].currency").value("USD"))
                .andExpect(jsonPath("$.marginInterestAccrued[0].tradeCount").value(1))
                .andExpect(jsonPath("$.marginInterestAccrued[0].marginInterest").value(10.0));
        postSummary(ADMIN, "{\"taxYear\":2025}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(1))
                .andExpect(jsonPath("$.totals[0].marginInterest").value(20.0))
                .andExpect(jsonPath("$.marginInterestAccrued[0].marginInterest").value(10.0));
        postSummary(ADMIN, "{\"taxYear\":2025,\"symbols\":[\"AAPL\"]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marginInterestAccrued.length()").value(0));
        postSummary(ADMIN, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marginInterestAccrued[0].marginInterest").value(20.0));
    }

    @Test
    void tradeLedgerIncludesNotesOnlyWhenRequested() throws Exception {
        tradeService.createTrade(new TradeRequest(
                "AAPL", AssetType.STOCK, Currency.USD, TradeDirection.LONG, new BigDecimal("1"),
                new BigDecimal("100.00"), new BigDecimal("101.00"), BigDecimal.ZERO, BigDecimal.ZERO, null,
                null, null, null, LocalDate.of(2025, 3, 3), LocalDate.of(2025, 3, 3), "=private note"
        ), ADMIN);

        CSVRecord withoutNotes = parseCsv(exportCsv(ADMIN, TRADE_LEDGER_EXPORT)).getFirst();
        CSVRecord withNotes = parseCsv(exportCsv(ADMIN,
                "{\"reportType\":\"TRADE_LEDGER\",\"includeNotes\":true}")).getFirst();

        assertThat(withoutNotes.get("notes")).isEmpty();
        assertThat(withNotes.get("notes")).isEqualTo("'=private note");
        assertThat(withNotes.get("quantity")).isEqualTo("1");
        assertThat(withNotes.get("recorded_realized_pnl")).isEqualTo("1.00");
    }

    private void assertSummaryTradeCount(String filters, int expectedTradeCount) throws Exception {
        postSummary(ADMIN, filters)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tradeCount").value(expectedTradeCount));
    }

    private List<String> exportedTradeIds(String filters) throws Exception {
        return parseCsv(exportCsv(ADMIN, "{\"reportType\":\"TRADE_LEDGER\",\"filters\":" + filters + "}")).stream()
                .map(record -> record.get("trade_id"))
                .toList();
    }

    private void assertExportFilename(String filters, String expectedFilename) throws Exception {
        postExport(ADMIN, "{\"reportType\":\"TRADE_LEDGER\",\"filters\":" + filters + "}")
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + expectedFilename + "\""
                ));
    }

    private ResultActions postSummary(String authId, String body) throws Exception {
        MockHttpServletRequestBuilder request = post(ApiPaths.REPORTS_SUMMARY).header("X-User-Id", authId);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(request);
    }

    private ResultActions postExport(String authId, String body) throws Exception {
        return mockMvc.perform(post(ApiPaths.REPORTS_EXPORTS)
                .header("X-User-Id", authId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String exportCsv(String authId, String body) throws Exception {
        return postExport(authId, body)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<CSVRecord> parseCsv(String csv) throws IOException {
        try (CSVParser parser = CSVParser.parse(csv, CSVFormat.DEFAULT.builder().setHeader().get())) {
            return parser.getRecords();
        }
    }

    private TradeResponse recordWin(String authId, String symbol, UUID accountId, LocalDate closedOn) {
        return recordStock(authId, symbol, Currency.USD, TradeDirection.LONG, "100.00", "110.00", accountId,
                closedOn, closedOn);
    }

    private TradeResponse recordStock(
            String authId,
            String symbol,
            Currency currency,
            TradeDirection direction,
            String entryPrice,
            String exitPrice,
            UUID accountId,
            LocalDate openedOn,
            LocalDate closedOn
    ) {
        return tradeService.createTrade(new TradeRequest(
                symbol, AssetType.STOCK, currency, direction, new BigDecimal("10"),
                new BigDecimal(entryPrice), new BigDecimal(exitPrice), BigDecimal.ZERO, BigDecimal.ZERO, accountId,
                null, null, null, openedOn, closedOn, null
        ), authId);
    }

    private void grantPass(String authId, int taxYear, TaxYearPassStatus status) {
        User user = userService.getOrCreateUser(authId, authId);
        TaxYearPass pass = new TaxYearPass();
        pass.setUserId(user.getId());
        pass.setTaxYear(taxYear);
        pass.setStatus(status);
        taxYearPassRepository.save(pass);
    }

    private UUID createAccount(String authId, String name, boolean taxFree) {
        Account account = new Account();
        account.setUserId(authId);
        account.setName(name);
        account.setTaxFree(taxFree);
        return accountRepository.save(account).getId();
    }
}
