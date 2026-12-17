package com.transactionapi.service;

import com.transactionapi.constants.Currency;
import com.transactionapi.repository.ExchangeRateRepository;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bank of Canada daily USD/CAD (series FXUSDCAD, Canadian dollars per US dollar), as CRA expects for
 * converting each transaction on its date. History since 2017 ships in {@code fx/bank-of-canada-usd-cad.csv}
 * (source: Bank of Canada); later days come from the app's daily rate feed in {@code exchange_rates}, which
 * stores US dollars per Canadian dollar and is inverted here.
 */
@Component
public class UsdCadRates {

    static final String BANK_OF_CANADA_HISTORY = "fx/bank-of-canada-usd-cad.csv";

    private final NavigableMap<LocalDate, BigDecimal> bankOfCanadaHistory;
    private final ExchangeRateRepository exchangeRateRepository;

    public UsdCadRates(ExchangeRateRepository exchangeRateRepository) {
        this.exchangeRateRepository = exchangeRateRepository;
        this.bankOfCanadaHistory = Collections.unmodifiableNavigableMap(readHistory());
    }

    /** Every known daily rate: the shipped history, then the feed's later days. */
    public RateTable load() {
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>(bankOfCanadaHistory);
        exchangeRateRepository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(
                        Currency.CAD, Currency.USD, bankOfCanadaHistory.lastKey())
                .stream()
                .filter(rate -> rate.getRate().signum() > 0)
                .forEach(rate -> rates.put(
                        rate.getEffectiveDate(),
                        BigDecimal.ONE.divide(rate.getRate(), 4, RoundingMode.HALF_UP)
                ));
        return new RateTable(rates, LocalDate.now());
    }

    private static NavigableMap<LocalDate, BigDecimal> readHistory() {
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        ClassPathResource resource = new ClassPathResource(BANK_OF_CANADA_HISTORY);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null) {
                String[] cells = line.split(",");
                rates.put(LocalDate.parse(cells[0]), new BigDecimal(cells[1]));
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + BANK_OF_CANADA_HISTORY, ex);
        }
        if (rates.isEmpty()) {
            throw new IllegalStateException(BANK_OF_CANADA_HISTORY + " has no rates");
        }
        return rates;
    }

    /**
     * Daily CAD-per-USD rates. Weekends and holidays use the latest earlier business day. A date after
     * {@code today} hasn't happened yet (a trade logged with a future close date), so it uses the latest
     * published rate: a provisional estimate, which the reports flag.
     */
    public static final class RateTable {

        /** Long enough for holiday stretches; a longer gap means the daily feed stopped. */
        static final int MAX_DAYS_BACK = 7;

        private final NavigableMap<LocalDate, BigDecimal> cadPerUsdByDate;
        private final LocalDate today;

        public RateTable(NavigableMap<LocalDate, BigDecimal> cadPerUsdByDate, LocalDate today) {
            this.cadPerUsdByDate = cadPerUsdByDate;
            this.today = today;
        }

        /** Rates for dates after this day are provisional. */
        public LocalDate today() {
            return today;
        }

        /** CAD per unit of {@code currency} on {@code date}: 1 for CAD. */
        public BigDecimal cadPer(Currency currency, LocalDate date) {
            return currency == Currency.CAD ? BigDecimal.ONE : cadPerUsdOn(date);
        }

        public BigDecimal cadPerUsdOn(LocalDate date) {
            // Today's lookup keeps the 7-day check, so a stopped feed still fails instead of going provisional.
            LocalDate rateDate = date.isAfter(today) ? today : date;
            Map.Entry<LocalDate, BigDecimal> entry = cadPerUsdByDate.floorEntry(rateDate);
            if (entry == null || entry.getKey().isBefore(rateDate.minusDays(MAX_DAYS_BACK))) {
                throw new ResponseStatusException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "No Bank of Canada USD/CAD rate within " + MAX_DAYS_BACK + " days before " + rateDate
                );
            }
            return entry.getValue();
        }

        /**
         * The mean of the year's daily rates, 4 decimals, for amounts spread over the year such as interest. A
         * finished year must have rates from its first week through its last, so a feed that stopped early
         * can't pass off a part-year average; the current year averages the days so far, and a year that hasn't
         * started takes the latest published rate, provisionally.
         */
        public BigDecimal annualAverageCadPerUsd(int year) {
            if (year > today.getYear()) {
                return cadPerUsdOn(today);
            }
            LocalDate yearStart = LocalDate.of(year, 1, 1);
            LocalDate yearEnd = LocalDate.of(year, 12, 31);
            NavigableMap<LocalDate, BigDecimal> yearRates = cadPerUsdByDate.subMap(yearStart, true, yearEnd, true);
            boolean finishedYear = year < today.getYear();
            boolean incomplete = yearRates.isEmpty()
                    || yearRates.firstKey().isAfter(yearStart.plusDays(MAX_DAYS_BACK))
                    || (finishedYear && yearRates.lastKey().isBefore(yearEnd.minusDays(MAX_DAYS_BACK)));
            if (incomplete) {
                throw new ResponseStatusException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "Bank of Canada USD/CAD rates for " + year + " are incomplete"
                                + (yearRates.isEmpty() ? "" : " (" + yearRates.firstKey() + " to " + yearRates.lastKey() + ")")
                );
            }
            return yearRates.values().stream()
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .divide(BigDecimal.valueOf(yearRates.size()), 4, RoundingMode.HALF_UP);
        }
    }
}
