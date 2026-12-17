package com.transactionapi.service;

import com.transactionapi.config.BillingSettings;
import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.TaxReportExportType;
import com.transactionapi.constants.TaxReportInstrument;
import com.transactionapi.constants.TaxYearPassStatus;
import com.transactionapi.constants.TradeDirection;
import com.transactionapi.dto.PositionSummaryRow;
import com.transactionapi.dto.SummaryRow;
import com.transactionapi.dto.TaxReportExportRequest;
import com.transactionapi.dto.TaxReportFilters;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.dto.TaxReportSummaryResponse.MarginInterestAccrued;
import com.transactionapi.dto.TaxYearOverviewResponse;
import com.transactionapi.model.Trade;
import com.transactionapi.repository.AccountRepository;
import com.transactionapi.repository.TradeRepository;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Tax reports and exports over the caller's closed trades, filtered by optional tax year, accounts,
 * symbols and more. Every report goes through loadReportData, which checks the tax year, access and
 * account ownership before any trade is read. Admins read every year; anyone else needs a PAID tax year
 * pass for the year, and all-years reports stay admin-only. Amounts stay in each trade's recorded
 * currency and use its recorded realized P/L.
 */
@Service
// One snapshot for every query of a report, so a trade saved mid-report can't show up in the margin
// figures but not the totals, or under a stale account. Read-only transactions never fail to serialize.
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TaxReportService {

    public static final int EARLIEST_TAX_YEAR = 2000;

    private static final int REPURCHASE_WINDOW_DAYS = 30;
    static final int MAX_REPURCHASE_REVIEW_ROWS = 100_000;
    private static final String TOTAL_KEY = "ALL";
    private static final String TOTAL_LABEL = "All trades";
    private static final String UNASSIGNED_ACCOUNT_KEY = "UNASSIGNED";
    private static final Sort LEDGER_ORDER = Sort.by(Sort.Order.asc("closedAt"), Sort.Order.asc("id"));

    private static final int MAX_NAMED_ACCOUNTS_IN_FILENAME = 2;
    private static final int MAX_NAMED_SYMBOLS_IN_FILENAME = 3;
    private static final int MAX_ACCOUNT_NAME_LENGTH_IN_FILENAME = 24;
    private static final int MAX_FILTER_SUFFIX_LENGTH_IN_FILENAME = 60;

    private static final Comparator<SummaryRow> BY_CURRENCY =
            Comparator.comparing((SummaryRow row) -> row.currency().name());
    private static final Comparator<SummaryRow> CHRONOLOGICAL_ORDER =
            Comparator.comparing(SummaryRow::key).thenComparing(BY_CURRENCY);
    private static final Comparator<SummaryRow> ACCOUNT_ORDER =
            Comparator.comparing(SummaryRow::label, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(BY_CURRENCY)
                    .thenComparing(SummaryRow::key);
    private static final Comparator<SummaryRow> SYMBOL_ORDER =
            Comparator.comparing(SummaryRow::netRealizedPnl, Comparator.reverseOrder())
                    .thenComparing(SummaryRow::key)
                    .thenComparing(BY_CURRENCY);
    private static final Comparator<SummaryRow> INSTRUMENT_ORDER =
            Comparator.comparing((SummaryRow row) -> TaxReportInstrument.valueOf(row.key())).thenComparing(BY_CURRENCY);
    private static final Comparator<PositionSummaryRow> POSITION_ORDER =
            Comparator.comparing(PositionSummaryRow::symbol)
                    .thenComparing(PositionSummaryRow::instrument)
                    .thenComparing(PositionSummaryRow::direction)
                    .thenComparing(row -> row.currency().name());
    private static final Comparator<SummaryRow> TAX_TREATMENT_ORDER =
            Comparator.comparing((SummaryRow row) -> TaxTreatment.valueOf(row.key())).thenComparing(BY_CURRENCY);

    // UUID.compareTo is signed; comparing the canonical strings matches PostgreSQL's uuid ordering.
    private static final Comparator<RepurchaseMatch> REPURCHASE_REVIEW_ORDER =
            Comparator.comparing((RepurchaseMatch match) -> match.lossTrade().getClosedAt())
                    .thenComparing(match -> match.lossTrade().getId().toString())
                    .thenComparing(match -> match.matchTrade().getOpenedAt())
                    .thenComparing(match -> match.matchTrade().getId().toString());

    private final TradeRepository tradeRepository;
    private final AccountRepository accountRepository;
    private final TaxReportCsvWriter taxReportCsvWriter;
    private final TaxReportPdfWriter taxReportPdfWriter;
    private final TaxYearPassService taxYearPassService;
    private final BillingSettings billingSettings;
    private final TaxReportXlsxWriter taxReportXlsxWriter;
    private final UsdCadRates usdCadRates;

    public TaxReportService(
            TradeRepository tradeRepository,
            AccountRepository accountRepository,
            TaxReportCsvWriter taxReportCsvWriter,
            TaxReportPdfWriter taxReportPdfWriter,
            TaxYearPassService taxYearPassService,
            BillingSettings billingSettings,
            TaxReportXlsxWriter taxReportXlsxWriter,
            UsdCadRates usdCadRates
    ) {
        this.tradeRepository = tradeRepository;
        this.accountRepository = accountRepository;
        this.taxReportCsvWriter = taxReportCsvWriter;
        this.taxReportPdfWriter = taxReportPdfWriter;
        this.taxYearPassService = taxYearPassService;
        this.billingSettings = billingSettings;
        this.taxReportXlsxWriter = taxReportXlsxWriter;
        this.usdCadRates = usdCadRates;
    }

    /** An export file: the attachment filename it downloads as, and its bytes. */
    public record TaxReportExport(String filename, byte[] content) {
    }

    public int currentTaxYear() {
        return Year.now().getValue();
    }

    /**
     * Free: every year with a closed trade plus the current year, newest first, with each year's symbols
     * and pass status. A year is unlocked for admins or with a PAID pass. Purchasable ignores admin access,
     * so admins can test checkout.
     */
    public TaxYearOverviewResponse overview(TaxReportReader reader) {
        String authUserId = reader.user().getAuthId();
        Map<Integer, Long> closedTradeCountByYear = new HashMap<>();
        Map<Integer, Set<String>> symbolsByYear = new HashMap<>();
        for (TradeRepository.TaxYearSymbolTradeCountProjection row
                : tradeRepository.countClosedTradesByTaxYearAndSymbol(authUserId)) {
            closedTradeCountByYear.merge(row.getTaxYear(), row.getClosedTradeCount(), Long::sum);
            symbolsByYear.computeIfAbsent(row.getTaxYear(), ignored -> new TreeSet<>()).add(row.getSymbol());
        }
        Map<Integer, TaxYearPassStatus> passStatusByYear = taxYearPassService.effectiveStatusByYear(reader.user());
        boolean checkoutEnabled = billingSettings.isCheckoutEnabled();

        Set<Integer> taxYears = new TreeSet<>(Comparator.reverseOrder());
        taxYears.addAll(closedTradeCountByYear.keySet());
        int currentTaxYear = currentTaxYear();
        taxYears.add(currentTaxYear);

        List<TaxYearOverviewResponse.TaxYear> years = taxYears.stream()
                .map(taxYear -> {
                    TaxYearPassStatus passStatus = passStatusByYear.get(taxYear);
                    boolean paid = passStatus == TaxYearPassStatus.PAID;
                    boolean purchasable = checkoutEnabled
                            && !paid
                            && passStatus != TaxYearPassStatus.PROCESSING
                            && taxYear >= EARLIEST_TAX_YEAR
                            && taxYear <= currentTaxYear;
                    return new TaxYearOverviewResponse.TaxYear(
                            taxYear,
                            closedTradeCountByYear.getOrDefault(taxYear, 0L),
                            List.copyOf(symbolsByYear.getOrDefault(taxYear, Set.of())),
                            passStatus,
                            reader.admin() || paid,
                            purchasable
                    );
                })
                .toList();
        TaxYearOverviewResponse.DisplayPrice price = billingSettings.hasDisplayPrice()
                ? new TaxYearOverviewResponse.DisplayPrice(billingSettings.getPriceCents(), billingSettings.getPriceCurrency())
                : null;
        return new TaxYearOverviewResponse(currentTaxYear, checkoutEnabled, price, reader.admin(), years);
    }

    public TaxReportSummaryResponse summary(TaxReportReader reader, TaxReportFilters filters) {
        return summarize(loadReportData(reader, filters));
    }

    /**
     * The requested export: UTF-8 CSV, where a valid empty result is the header row only, or the PDF
     * report of the summary.
     */
    public TaxReportExport export(TaxReportReader reader, TaxReportExportRequest request) {
        TaxReportData data = loadReportData(reader, request.filters());
        byte[] content = switch (request.reportType()) {
            case TRANSACTIONS -> utf8(taxReportCsvWriter.transactions(loadTransactions(data), data.accounts()));
            case TRADE_LEDGER -> utf8(taxReportCsvWriter.tradeLedger(
                    data.trades(),
                    data.accounts(),
                    Boolean.TRUE.equals(request.includeNotes())
            ));
            case WORKBOOK -> workbook(data);
            case PDF_REPORT -> taxReportPdfWriter.report(
                    summarize(data),
                    loadCraReport(data),
                    describeFilters(data.filters(), data.accounts()),
                    LocalDate.now()
            );
        };
        return new TaxReportExport(exportFilename(request.reportType(), data.filters(), data.accounts()), content);
    }

    private static byte[] utf8(String csv) {
        return csv.getBytes(StandardCharsets.UTF_8);
    }

    /** Admins read any year and all years; anyone else needs a PAID pass for the one year requested. */
    private void requireAccess(TaxReportReader reader, Integer taxYear) {
        if (reader.admin()) {
            return;
        }
        if (taxYear == null) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Choose a tax year: a tax year pass unlocks one year at a time"
            );
        }
        taxYearPassService.requirePaidPass(reader.user(), taxYear);
    }

    /**
     * Tax years start at {@link #EARLIEST_TAX_YEAR}. Admins also read a year that hasn't started, from trades
     * logged with a future close date; a pass can't be bought for one, so anyone else stops at the current year.
     */
    private void requireValidTaxYear(TaxReportReader reader, Integer taxYear) {
        if (taxYear == null) {
            return;
        }
        if (reader.admin()) {
            if (taxYear < EARLIEST_TAX_YEAR) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Tax year must be " + EARLIEST_TAX_YEAR + " or later"
                );
            }
            return;
        }
        int currentTaxYear = currentTaxYear();
        if (taxYear < EARLIEST_TAX_YEAR || taxYear > currentTaxYear) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Tax year must be between " + EARLIEST_TAX_YEAR + " and " + currentTaxYear
            );
        }
    }

    private TaxReportData loadReportData(TaxReportReader reader, TaxReportFilters requestedFilters) {
        SelectedFilters filters = SelectedFilters.of(requestedFilters);
        requireValidTaxYear(reader, filters.taxYear());
        requireAccess(reader, filters.taxYear());
        String authUserId = reader.user().getAuthId();

        ReportAccounts accounts = ReportAccounts.of(accountRepository.findByUserIdOrderByCreatedAtDesc(authUserId));
        if (!filters.accountIds().stream().allMatch(accounts::owns)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account access denied");
        }

        Specification<Trade> closedTrades = matchingFilters(authUserId, filters);
        Specification<Trade> marginTrades = matchingFilters(authUserId, filters).and(onMargin());
        if (filters.taxYear() != null) {
            LocalDate yearStart = LocalDate.of(filters.taxYear(), 1, 1);
            LocalDate nextYearStart = yearStart.plusYears(1);
            closedTrades = closedTrades.and(closedBetween(yearStart, nextYearStart));
            marginTrades = marginTrades.and(heldBetween(yearStart, nextYearStart));
        }
        return new TaxReportData(
                authUserId,
                filters,
                tradeRepository.findAll(closedTrades, LEDGER_ORDER),
                tradeRepository.findAll(marginTrades),
                accounts
        );
    }

    private TaxReportSummaryResponse summarize(TaxReportData data) {
        int repurchaseFlagCount = countRepurchaseFlags(data.trades(), loadRepurchaseCandidates(data), data.accounts());
        return buildSummary(
                data.filters().taxYear(),
                data.trades(),
                data.marginTrades(),
                data.accounts(),
                repurchaseFlagCount
        );
    }

    /**
     * Every (loss, match) pair, refused with 422 past {@link #MAX_REPURCHASE_REVIEW_ROWS} rows. A dense
     * single-ticker history can pair every loss with hundreds of trades, and the export holds all rows.
     */
    private byte[] workbook(TaxReportData data) {
        List<Trade> candidateTrades = loadRepurchaseCandidates(data);
        long pairCount = countRepurchasePairs(data.trades(), candidateTrades, data.accounts());
        // A dense single-ticker history can pair every loss with hundreds of trades; past the limit the
        // sheet says so instead of listing them.
        List<RepurchaseMatch> repurchaseReview = pairCount > MAX_REPURCHASE_REVIEW_ROWS
                ? null
                : reviewRepurchases(data.trades(), candidateTrades, data.accounts());
        return taxReportXlsxWriter.workbook(
                summarize(data),
                loadCraReport(data),
                repurchaseReview,
                pairCount,
                data.accounts(),
                describeFilters(data.filters(), data.accounts()),
                LocalDate.now()
        );
    }

    /**
     * Both sides of the filtered trades, keeping only rows dated in the tax year: a trade opened in December
     * and closed in January has its opening row in one year and its closing row in the next.
     */
    private List<TaxTransaction> loadTransactions(TaxReportData data) {
        SelectedFilters filters = data.filters();
        Specification<Trade> trades = matchingFilters(data.authUserId(), filters);
        if (filters.taxYear() != null) {
            LocalDate yearStart = LocalDate.of(filters.taxYear(), 1, 1);
            trades = trades.and(heldBetween(yearStart, yearStart.plusYears(1))
                    .or(closedBetween(yearStart, yearStart.plusYears(1))));
        }
        List<Trade> filteredTrades = tradeRepository.findAll(trades, LEDGER_ORDER);
        Set<String> symbols = filteredTrades.stream().map(Trade::getSymbol).collect(Collectors.toSet());
        // Assignments are read from share trades in any account or asset type, whatever the filters.
        OptionOutcomes outcomes = OptionOutcomes.infer(tradesOfSymbols(data.authUserId(), symbols));
        return TaxTransaction.of(filteredTrades, outcomes).stream()
                .filter(transaction -> filters.taxYear() == null || transaction.date().getYear() == filters.taxYear())
                .toList();
    }

    /**
     * The CRA view needs every trade of the symbols in scope, in every account and year, so only the symbol
     * filter narrows it: cost is pooled across accounts and superficial losses look past the year end.
     */
    private CraTaxReport loadCraReport(TaxReportData data) {
        Set<String> symbols = data.filters().symbols();
        List<Trade> trades = symbols.isEmpty()
                ? tradeRepository.findAllForUser(data.authUserId())
                : tradesOfSymbols(data.authUserId(), symbols);
        return CraTaxCalculator.compute(
                data.filters().taxYear(),
                trades,
                data.accounts(),
                OptionOutcomes.infer(trades),
                usdCadRates.load()
        );
    }

    private List<Trade> tradesOfSymbols(String authUserId, Set<String> symbols) {
        if (symbols.isEmpty()) {
            return List.of();
        }
        return tradeRepository.findAll(
                (root, query, criteriaBuilder) -> criteriaBuilder.and(
                        criteriaBuilder.equal(root.get("userId"), authUserId),
                        root.get("symbol").in(symbols)
                ),
                LEDGER_ORDER
        );
    }

    /** Same-symbol trades that could match a filtered taxable loss, from every account, ignoring filters. */
    private List<Trade> loadRepurchaseCandidates(TaxReportData data) {
        List<Trade> lossTrades = repurchaseLossTrades(data.trades(), data.accounts());
        if (lossTrades.isEmpty()) {
            return List.of();
        }
        Set<String> lossSymbols = lossTrades.stream()
                .map(Trade::getSymbol)
                .collect(Collectors.toCollection(TreeSet::new));
        // Trades are in close-date order, so the first and last loss bound every loss's window.
        return tradeRepository.findByUserIdAndSymbolInAndOpenedAtBetween(
                data.authUserId(),
                lossSymbols,
                lossTrades.getFirst().getClosedAt().minusDays(REPURCHASE_WINDOW_DAYS),
                lossTrades.getLast().getClosedAt().plusDays(REPURCHASE_WINDOW_DAYS)
        );
    }

    /** The caller's trades that pass every filter, with no date condition. */
    private static Specification<Trade> matchingFilters(String authUserId, SelectedFilters filters) {
        return (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(criteriaBuilder.equal(root.get("userId"), authUserId));

            Path<UUID> accountId = root.get("accountId");
            if (!filters.accountIds().isEmpty() && filters.includeUnassigned()) {
                predicates.add(criteriaBuilder.or(accountId.in(filters.accountIds()), criteriaBuilder.isNull(accountId)));
            } else if (!filters.accountIds().isEmpty()) {
                predicates.add(accountId.in(filters.accountIds()));
            } else if (filters.includeUnassigned()) {
                predicates.add(criteriaBuilder.isNull(accountId));
            }

            if (!filters.symbols().isEmpty()) {
                predicates.add(root.get("symbol").in(filters.symbols()));
            }
            if (!filters.assetTypes().isEmpty()) {
                predicates.add(root.get("assetType").in(filters.assetTypes()));
            }
            if (!filters.currencies().isEmpty()) {
                predicates.add(root.get("currency").in(filters.currencies()));
            }
            if (!filters.directions().isEmpty()) {
                predicates.add(root.get("direction").in(filters.directions()));
            }
            return criteriaBuilder.and(predicates.toArray(Predicate[]::new));
        };
    }

    private static Specification<Trade> closedBetween(LocalDate startInclusive, LocalDate endExclusive) {
        return (root, query, criteriaBuilder) -> criteriaBuilder.and(
                criteriaBuilder.greaterThanOrEqualTo(root.get("closedAt"), startInclusive),
                criteriaBuilder.lessThan(root.get("closedAt"), endExclusive)
        );
    }

    private static Specification<Trade> onMargin() {
        return (root, query, criteriaBuilder) -> criteriaBuilder.greaterThan(root.get("marginRate"), BigDecimal.ZERO);
    }

    /** Trades held for at least part of {@code [startInclusive, endExclusive)}, like the dashboard's yearly margin. */
    private static Specification<Trade> heldBetween(LocalDate startInclusive, LocalDate endExclusive) {
        return (root, query, criteriaBuilder) -> criteriaBuilder.and(
                criteriaBuilder.lessThan(root.get("openedAt"), endExclusive),
                criteriaBuilder.greaterThan(root.get("closedAt"), startInclusive)
        );
    }

    /** {@code taxYear} null means all years. */
    static TaxReportSummaryResponse buildSummary(
            Integer taxYear,
            List<Trade> trades,
            List<Trade> marginTrades,
            ReportAccounts accounts,
            int repurchaseFlagCount
    ) {
        return new TaxReportSummaryResponse(
                taxYear,
                trades.size(),
                trades.stream().map(Trade::getClosedAt).min(Comparator.naturalOrder()).orElse(null),
                trades.stream().map(Trade::getClosedAt).max(Comparator.naturalOrder()).orElse(null),
                repurchaseFlagCount,
                summarizeBy(trades, trade -> new SummaryGroup(TOTAL_KEY, TOTAL_LABEL, null), BY_CURRENCY),
                summarizeBy(trades, TaxReportService::yearGroup, CHRONOLOGICAL_ORDER),
                summarizeBy(trades, TaxReportService::monthGroup, CHRONOLOGICAL_ORDER),
                summarizeBy(trades, trade -> accountGroup(trade, accounts), ACCOUNT_ORDER),
                summarizeBy(trades, trade -> new SummaryGroup(trade.getSymbol(), trade.getSymbol(), null), SYMBOL_ORDER),
                summarizePositions(trades),
                summarizeBy(trades, TaxReportService::instrumentGroup, INSTRUMENT_ORDER),
                summarizeBy(trades, trade -> TaxTreatment.of(trade, accounts).group(), TAX_TREATMENT_ORDER),
                marginInterestAccrued(taxYear, marginTrades)
        );
    }

    /**
     * Margin interest accrued per currency. For a tax year it matches the dashboard's yearly margin: a
     * position held across a year end is split by days. For all years it is each trade's whole holding.
     * Trades accruing nothing are left out.
     */
    static List<MarginInterestAccrued> marginInterestAccrued(Integer taxYear, List<Trade> marginTrades) {
        Map<Currency, BigDecimal> interestByCurrency = new TreeMap<>(Comparator.comparing(Currency::name));
        Map<Currency, Integer> tradeCountByCurrency = new HashMap<>();
        for (Trade trade : marginTrades) {
            BigDecimal accrued = taxYear == null
                    ? TradeCalculations.marginInterest(trade)
                    : TradeCalculations.marginInterestAccruedBetween(
                            trade, LocalDate.of(taxYear, 1, 1), LocalDate.of(taxYear + 1, 1, 1));
            if (accrued.signum() == 0) {
                continue;
            }
            interestByCurrency.merge(trade.getCurrency(), accrued, BigDecimal::add);
            tradeCountByCurrency.merge(trade.getCurrency(), 1, Integer::sum);
        }
        return interestByCurrency.entrySet().stream()
                .map(entry -> new MarginInterestAccrued(
                        entry.getKey(),
                        tradeCountByCurrency.get(entry.getKey()),
                        money(entry.getValue())
                ))
                .toList();
    }

    /** Losses eligible for the repurchase review: recorded realized P/L below zero in a taxable account. */
    static List<Trade> repurchaseLossTrades(List<Trade> filteredTrades, ReportAccounts accounts) {
        return filteredTrades.stream()
                .filter(trade -> trade.getRealizedPnl().signum() < 0)
                .filter(trade -> !accounts.isTaxFree(trade.getAccountId()))
                .toList();
    }

    /**
     * Pairs each taxable loss in {@code filteredTrades} with every other candidate trade of the same
     * symbol opened within 30 days of the loss closing, inclusive. Candidates are not filtered by
     * account or report filters.
     */
    static List<RepurchaseMatch> reviewRepurchases(
            List<Trade> filteredTrades,
            List<Trade> candidateTrades,
            ReportAccounts accounts
    ) {
        RepurchaseCandidates candidates = RepurchaseCandidates.of(candidateTrades);
        List<RepurchaseMatch> matches = new ArrayList<>();
        for (Trade lossTrade : repurchaseLossTrades(filteredTrades, accounts)) {
            for (Trade candidate : candidates.matchesFor(lossTrade)) {
                matches.add(new RepurchaseMatch(
                        lossTrade,
                        candidate,
                        ChronoUnit.DAYS.between(lossTrade.getClosedAt(), candidate.getOpenedAt()),
                        isPossibleSamePosition(lossTrade, candidate)
                ));
            }
        }
        matches.sort(REPURCHASE_REVIEW_ORDER);
        return matches;
    }

    /** The number of rows {@link #reviewRepurchases} would return, without building them. */
    static long countRepurchasePairs(List<Trade> filteredTrades, List<Trade> candidateTrades, ReportAccounts accounts) {
        RepurchaseCandidates candidates = RepurchaseCandidates.of(candidateTrades);
        return repurchaseLossTrades(filteredTrades, accounts).stream()
                .mapToLong(lossTrade -> candidates.matchesFor(lossTrade).size())
                .sum();
    }

    /**
     * Distinct losses with at least one match that is not just another part of the same position. Stops
     * at the first such match per loss, so the summary never builds the full review.
     */
    static int countRepurchaseFlags(List<Trade> filteredTrades, List<Trade> candidateTrades, ReportAccounts accounts) {
        RepurchaseCandidates candidates = RepurchaseCandidates.of(candidateTrades);
        return (int) repurchaseLossTrades(filteredTrades, accounts).stream()
                .filter(lossTrade -> candidates.matchesFor(lossTrade).stream()
                        .anyMatch(candidate -> !isPossibleSamePosition(lossTrade, candidate)))
                .count();
    }

    /**
     * The same instrument (asset type, and for options the same type, strike and expiry), open date, account
     * (including both unassigned) and direction: usually one position closed in parts.
     */
    private static boolean isPossibleSamePosition(Trade lossTrade, Trade candidate) {
        return candidate.getOpenedAt().equals(lossTrade.getOpenedAt())
                && Objects.equals(candidate.getAccountId(), lossTrade.getAccountId())
                && candidate.getDirection() == lossTrade.getDirection()
                && sameInstrument(lossTrade, candidate);
    }

    private static boolean sameInstrument(Trade left, Trade right) {
        if (left.getAssetType() != right.getAssetType()) {
            return false;
        }
        if (left.getAssetType() != AssetType.OPTION) {
            return true;
        }
        return left.getOptionType() == right.getOptionType()
                && Objects.equals(left.getExpiryDate(), right.getExpiryDate())
                && left.getStrikePrice() != null && right.getStrikePrice() != null
                && left.getStrikePrice().compareTo(right.getStrikePrice()) == 0;
    }

    /** Candidate trades per symbol, sorted by open date, so each loss's window is found by binary search. */
    private record RepurchaseCandidates(Map<String, List<Trade>> bySymbolByOpenDate) {

        static RepurchaseCandidates of(List<Trade> candidateTrades) {
            Map<String, List<Trade>> bySymbol = new HashMap<>();
            for (Trade trade : candidateTrades) {
                bySymbol.computeIfAbsent(trade.getSymbol(), ignored -> new ArrayList<>()).add(trade);
            }
            bySymbol.values().forEach(trades -> trades.sort(Comparator.comparing(Trade::getOpenedAt)));
            return new RepurchaseCandidates(bySymbol);
        }

        /** Same-symbol trades opened within 30 days of the loss closing, inclusive, other than the loss itself. */
        List<Trade> matchesFor(Trade lossTrade) {
            List<Trade> sameSymbol = bySymbolByOpenDate.getOrDefault(lossTrade.getSymbol(), List.of());
            LocalDate windowStart = lossTrade.getClosedAt().minusDays(REPURCHASE_WINDOW_DAYS);
            LocalDate windowEnd = lossTrade.getClosedAt().plusDays(REPURCHASE_WINDOW_DAYS);
            List<Trade> window = sameSymbol.subList(
                    firstOpenedOnOrAfter(sameSymbol, windowStart),
                    firstOpenedOnOrAfter(sameSymbol, windowEnd.plusDays(1))
            );
            return window.stream()
                    .filter(candidate -> !candidate.getId().equals(lossTrade.getId()))
                    .toList();
        }

        private static int firstOpenedOnOrAfter(List<Trade> sortedByOpenDate, LocalDate date) {
            int low = 0;
            int high = sortedByOpenDate.size();
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (sortedByOpenDate.get(middle).getOpenedAt().isBefore(date)) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low;
        }
    }

    /**
     * {@code tradelog-<year or all-years>-<report>[-<filters>].<csv|pdf>}, so exports for different accounts or
     * symbols don't collide in a downloads folder. The suffix names up to two accounts (lower-case),
     * {@code unassigned}, up to three symbols, then any asset type, currency and direction filters; longer
     * selections become counts, and a suffix that is still too long becomes {@code filtered}.
     */
    static String exportFilename(TaxReportExportType reportType, SelectedFilters filters, ReportAccounts accounts) {
        List<String> accountParts = new ArrayList<>();
        filters.accountIds().forEach(accountId -> accountParts.add(
                filenamePart(accounts.name(accountId), MAX_ACCOUNT_NAME_LENGTH_IN_FILENAME, "account")
                        .toLowerCase(Locale.ROOT)
        ));
        if (filters.includeUnassigned()) {
            accountParts.add("unassigned");
        }
        List<String> parts = new ArrayList<>();
        if (accountParts.size() > MAX_NAMED_ACCOUNTS_IN_FILENAME) {
            parts.add(accountParts.size() + "-accounts");
        } else {
            parts.addAll(accountParts);
        }
        if (filters.symbols().size() > MAX_NAMED_SYMBOLS_IN_FILENAME) {
            parts.add(filters.symbols().size() + "-symbols");
        } else {
            filters.symbols().forEach(symbol -> parts.add(filenamePart(symbol, symbol.length(), "symbol")));
        }
        Stream.of(filters.assetTypes(), filters.currencies(), filters.directions())
                .flatMap(Set::stream)
                .forEach(value -> parts.add(value.name().toLowerCase(Locale.ROOT)));

        String base = "tradelog-" + (filters.taxYear() != null ? filters.taxYear() : "all-years") + "-" + reportType.slug();
        String extension = "." + reportType.format().fileExtension();
        if (parts.isEmpty()) {
            return base + extension;
        }
        String suffix = String.join("-", parts);
        return base + "-" + (suffix.length() > MAX_FILTER_SUFFIX_LENGTH_IN_FILENAME ? "filtered" : suffix) + extension;
    }

    /**
     * ASCII letters and digits joined by single hyphens, accents dropped (É -> E), cut to {@code maxLength};
     * {@code fallback} when nothing is left.
     */
    private static String filenamePart(String value, int maxLength, String fallback) {
        String part = Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .replaceAll("[^A-Za-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (part.length() > maxLength) {
            part = part.substring(0, maxLength).replaceAll("-+$", "");
        }
        return part.isEmpty() ? fallback : part;
    }

    /** One round-up row per symbol, instrument, direction and currency. */
    static List<PositionSummaryRow> summarizePositions(List<Trade> trades) {
        Map<PositionKey, PositionAccumulator> accumulators = new HashMap<>();
        for (Trade trade : trades) {
            PositionKey key = new PositionKey(
                    trade.getSymbol(),
                    TaxReportInstrument.of(trade),
                    trade.getDirection(),
                    trade.getCurrency()
            );
            accumulators.computeIfAbsent(key, ignored -> new PositionAccumulator()).add(trade);
        }
        return accumulators.entrySet().stream()
                .map(entry -> entry.getValue().toRow(entry.getKey()))
                .sorted(POSITION_ORDER)
                .toList();
    }

    /**
     * "2025 · IBKR, Unassigned · AAPL, MSFT · Options, CAD", naming what a report covers. Empty filters
     * read "All years", "All accounts" and "All symbols".
     */
    static String describeFilters(SelectedFilters filters, ReportAccounts accounts) {
        List<String> parts = new ArrayList<>();
        parts.add(filters.taxYear() != null ? filters.taxYear().toString() : "All years");
        List<String> accountNames = new ArrayList<>();
        filters.accountIds().forEach(accountId -> accountNames.add(accounts.name(accountId)));
        if (filters.includeUnassigned()) {
            accountNames.add(accounts.name(null));
        }
        parts.add(accountNames.isEmpty() ? "All accounts" : String.join(", ", accountNames));
        parts.add(filters.symbols().isEmpty() ? "All symbols" : String.join(", ", filters.symbols()));
        List<String> otherFilters = new ArrayList<>();
        filters.assetTypes().forEach(assetType -> otherFilters.add(assetType == AssetType.STOCK ? "Stocks" : "Options"));
        filters.currencies().forEach(currency -> otherFilters.add(currency.name()));
        filters.directions().forEach(direction -> otherFilters.add(direction == TradeDirection.LONG ? "Long" : "Short"));
        if (!otherFilters.isEmpty()) {
            parts.add(String.join(", ", otherFilters));
        }
        return String.join(" · ", parts);
    }

    private static SummaryGroup instrumentGroup(Trade trade) {
        TaxReportInstrument instrument = TaxReportInstrument.of(trade);
        return new SummaryGroup(instrument.name(), instrument.pluralLabel(), null);
    }

    private static SummaryGroup yearGroup(Trade trade) {
        String year = String.valueOf(trade.getClosedAt().getYear());
        return new SummaryGroup(year, year, null);
    }

    private static SummaryGroup monthGroup(Trade trade) {
        String month = YearMonth.from(trade.getClosedAt()).toString();
        return new SummaryGroup(month, month, null);
    }

    private static SummaryGroup accountGroup(Trade trade, ReportAccounts accounts) {
        UUID accountId = trade.getAccountId();
        return new SummaryGroup(
                accountId != null ? accountId.toString() : UNASSIGNED_ACCOUNT_KEY,
                accounts.name(accountId),
                accounts.isTaxFree(accountId)
        );
    }

    private static List<SummaryRow> summarizeBy(
            List<Trade> trades,
            Function<Trade, SummaryGroup> groupOf,
            Comparator<SummaryRow> rowOrder
    ) {
        Map<GroupInCurrency, SummaryAccumulator> accumulators = new HashMap<>();
        for (Trade trade : trades) {
            accumulators.computeIfAbsent(
                    new GroupInCurrency(groupOf.apply(trade), trade.getCurrency()),
                    ignored -> new SummaryAccumulator()
            ).add(trade);
        }
        return accumulators.entrySet().stream()
                .map(entry -> entry.getValue().toRow(entry.getKey().group(), entry.getKey().currency()))
                .sorted(rowOrder)
                .toList();
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** 100.0000000000 -> 100 and 1.50 -> 1.5, never exponent notation such as 1E+2. */
    private static BigDecimal withoutTrailingZeros(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    /**
     * Request filters, de-duplicated: symbols trimmed and upper-cased, nulls dropped, enum values in
     * declaration order. {@code taxYear} null means all years. {@code includeUnassigned} is false unless the
     * request says true.
     */
    record SelectedFilters(
            Integer taxYear,
            Set<UUID> accountIds,
            boolean includeUnassigned,
            Set<String> symbols,
            Set<AssetType> assetTypes,
            Set<Currency> currencies,
            Set<TradeDirection> directions
    ) {

        static SelectedFilters of(TaxReportFilters filters) {
            if (filters == null) {
                return new SelectedFilters(null, Set.of(), false, Set.of(), Set.of(), Set.of(), Set.of());
            }
            return new SelectedFilters(
                    filters.taxYear(),
                    distinctNonNull(filters.accountIds()),
                    Boolean.TRUE.equals(filters.includeUnassigned()),
                    normalizeSymbols(filters.symbols()),
                    enumSet(filters.assetTypes(), AssetType.class),
                    enumSet(filters.currencies(), Currency.class),
                    enumSet(filters.directions(), TradeDirection.class)
            );
        }

        private static Set<String> normalizeSymbols(List<String> symbols) {
            if (symbols == null) {
                return Set.of();
            }
            return symbols.stream()
                    .filter(Objects::nonNull)
                    .map(symbol -> symbol.trim().toUpperCase(Locale.ROOT))
                    .filter(symbol -> !symbol.isEmpty())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private static <T> Set<T> distinctNonNull(List<T> values) {
            if (values == null) {
                return Set.of();
            }
            return values.stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private static <E extends Enum<E>> Set<E> enumSet(List<E> values, Class<E> type) {
            EnumSet<E> set = EnumSet.noneOf(type);
            if (values != null) {
                values.stream().filter(Objects::nonNull).forEach(set::add);
            }
            return set;
        }
    }

    /** {@code trades} are the filtered closed trades; {@code marginTrades} the filtered margin trades held in the year. */
    private record TaxReportData(
            String authUserId,
            SelectedFilters filters,
            List<Trade> trades,
            List<Trade> marginTrades,
            ReportAccounts accounts
    ) {
    }

    private record SummaryGroup(String key, String label, Boolean taxFree) {
    }

    private record GroupInCurrency(SummaryGroup group, Currency currency) {
    }

    private record PositionKey(String symbol, TaxReportInstrument instrument, TradeDirection direction, Currency currency) {
    }

    /** Tax treatment keys in summary order. Unassigned trades count as taxable. */
    private enum TaxTreatment {
        TAXABLE("Taxable accounts"),
        TAX_FREE("Tax-free accounts");

        private final String label;

        TaxTreatment(String label) {
            this.label = label;
        }

        static TaxTreatment of(Trade trade, ReportAccounts accounts) {
            return accounts.isTaxFree(trade.getAccountId()) ? TAX_FREE : TAXABLE;
        }

        SummaryGroup group() {
            return new SummaryGroup(name(), label, this == TAX_FREE);
        }
    }

    private static final class SummaryAccumulator {
        private int tradeCount;
        private int winningTrades;
        private int losingTrades;
        private BigDecimal gains = BigDecimal.ZERO;
        private BigDecimal losses = BigDecimal.ZERO;
        private BigDecimal fees = BigDecimal.ZERO;
        private BigDecimal marginInterest = BigDecimal.ZERO;
        private BigDecimal netRealizedPnl = BigDecimal.ZERO;

        void add(Trade trade) {
            BigDecimal realizedPnl = trade.getRealizedPnl();
            tradeCount++;
            if (realizedPnl.signum() > 0) {
                winningTrades++;
                gains = gains.add(realizedPnl);
            } else if (realizedPnl.signum() < 0) {
                losingTrades++;
                losses = losses.add(realizedPnl);
            }
            fees = fees.add(trade.getFees());
            marginInterest = marginInterest.add(TradeCalculations.marginInterest(trade));
            netRealizedPnl = netRealizedPnl.add(realizedPnl);
        }

        SummaryRow toRow(SummaryGroup group, Currency currency) {
            return new SummaryRow(
                    group.key(),
                    group.label(),
                    currency,
                    group.taxFree(),
                    tradeCount,
                    winningTrades,
                    losingTrades,
                    money(gains),
                    money(losses),
                    money(fees),
                    money(marginInterest),
                    money(netRealizedPnl)
            );
        }
    }

    private static final class PositionAccumulator {
        private int tradeCount;
        private int winningTrades;
        private int losingTrades;
        private BigDecimal quantity = BigDecimal.ZERO;
        private BigDecimal buyPriceTimesQuantity = BigDecimal.ZERO;
        private BigDecimal sellPriceTimesQuantity = BigDecimal.ZERO;
        private BigDecimal totalBought = BigDecimal.ZERO;
        private BigDecimal totalSold = BigDecimal.ZERO;
        private BigDecimal fees = BigDecimal.ZERO;
        private BigDecimal marginInterest = BigDecimal.ZERO;
        private BigDecimal netRealizedPnl = BigDecimal.ZERO;
        private long daysHeld;

        void add(Trade trade) {
            boolean isShort = trade.getDirection() == TradeDirection.SHORT;
            BigDecimal buyPrice = isShort ? trade.getExitPrice() : trade.getEntryPrice();
            BigDecimal sellPrice = isShort ? trade.getEntryPrice() : trade.getExitPrice();
            BigDecimal tradeQuantity = trade.getQuantity();
            BigDecimal units = tradeQuantity.multiply(TradeCalculations.multiplier(trade.getAssetType()));
            BigDecimal realizedPnl = trade.getRealizedPnl();

            tradeCount++;
            if (realizedPnl.signum() > 0) {
                winningTrades++;
            } else if (realizedPnl.signum() < 0) {
                losingTrades++;
            }
            quantity = quantity.add(tradeQuantity);
            buyPriceTimesQuantity = buyPriceTimesQuantity.add(buyPrice.multiply(tradeQuantity));
            sellPriceTimesQuantity = sellPriceTimesQuantity.add(sellPrice.multiply(tradeQuantity));
            totalBought = totalBought.add(buyPrice.multiply(units));
            totalSold = totalSold.add(sellPrice.multiply(units));
            fees = fees.add(trade.getFees());
            marginInterest = marginInterest.add(TradeCalculations.marginInterest(trade));
            netRealizedPnl = netRealizedPnl.add(realizedPnl);
            daysHeld += Math.max(0, ChronoUnit.DAYS.between(trade.getOpenedAt(), trade.getClosedAt()));
        }

        PositionSummaryRow toRow(PositionKey key) {
            BigDecimal trades = BigDecimal.valueOf(tradeCount);
            return new PositionSummaryRow(
                    key.symbol(),
                    key.instrument(),
                    key.direction(),
                    key.currency(),
                    tradeCount,
                    winningTrades,
                    losingTrades,
                    withoutTrailingZeros(quantity),
                    buyPriceTimesQuantity.divide(quantity, 4, RoundingMode.HALF_UP),
                    sellPriceTimesQuantity.divide(quantity, 4, RoundingMode.HALF_UP),
                    money(totalBought),
                    money(totalSold),
                    money(fees),
                    money(marginInterest),
                    money(netRealizedPnl),
                    netRealizedPnl.divide(trades, 2, RoundingMode.HALF_UP),
                    netRealizedPnl.divide(quantity, 2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(daysHeld).divide(trades, 1, RoundingMode.HALF_UP)
            );
        }
    }
}
