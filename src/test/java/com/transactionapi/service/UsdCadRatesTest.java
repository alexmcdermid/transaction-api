package com.transactionapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.transactionapi.constants.Currency;
import com.transactionapi.model.ExchangeRate;
import com.transactionapi.repository.ExchangeRateRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class UsdCadRatesTest {

    private final ExchangeRateRepository repository = mock(ExchangeRateRepository.class);

    @Test
    void shipsBankOfCanadaDailyRatesSince2017() {
        when(repository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(any(), any(), any()))
                .thenReturn(List.of());

        UsdCadRates.RateTable rates = new UsdCadRates(repository).load();

        assertThat(rates.cadPerUsdOn(LocalDate.of(2017, 1, 3))).isEqualByComparingTo("1.3435");
        assertThat(rates.cadPerUsdOn(LocalDate.of(2026, 12, 16))).isEqualByComparingTo("1.4470");
        assertThat(rates.cadPer(Currency.CAD, LocalDate.of(2017, 1, 3))).isEqualByComparingTo("1");
    }

    @Test
    void weekendsUseTheLatestEarlierBusinessDay() {
        when(repository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(any(), any(), any()))
                .thenReturn(List.of());
        UsdCadRates.RateTable rates = new UsdCadRates(repository).load();

        // 2025-03-08 and 09 are a weekend.
        assertThat(rates.cadPerUsdOn(LocalDate.of(2025, 3, 9))).isEqualByComparingTo(rates.cadPerUsdOn(LocalDate.of(2025, 3, 7)));
    }

    @Test
    void laterDaysComeFromTheDailyFeedInverted() {
        ExchangeRate feedRow = new ExchangeRate();
        feedRow.setBaseCurrency(Currency.CAD);
        feedRow.setQuoteCurrency(Currency.USD);
        feedRow.setEffectiveDate(LocalDate.of(2026, 12, 17));
        feedRow.setRate(new BigDecimal("0.700000"));
        when(repository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(
                eq(Currency.CAD), eq(Currency.USD), eq(LocalDate.of(2026, 12, 16))))
                .thenReturn(List.of(feedRow));

        UsdCadRates.RateTable rates = new UsdCadRates(repository).load();

        assertThat(rates.cadPerUsdOn(LocalDate.of(2026, 12, 17))).isEqualByComparingTo("1.4286");
    }

    @Test
    void aGapLongerThanAWeekIsAnErrorNotAStaleRate() {
        when(repository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(any(), any(), any()))
                .thenReturn(List.of());
        UsdCadRates.RateTable rates = new UsdCadRates(repository).load();

        assertThatThrownBy(() -> rates.cadPerUsdOn(LocalDate.of(2027, 2, 1)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("No Bank of Canada USD/CAD rate within 7 days before 2027-02-01");
        assertThatThrownBy(() -> rates.cadPerUsdOn(LocalDate.of(2016, 12, 30)))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void aFinishedYearWithRatesMissingAtEitherEndHasNoAverage() {
        java.util.NavigableMap<LocalDate, BigDecimal> firstHalfOnly = new java.util.TreeMap<>();
        firstHalfOnly.put(LocalDate.of(2025, 1, 2), new BigDecimal("1.4000"));
        firstHalfOnly.put(LocalDate.of(2025, 6, 30), new BigDecimal("1.3600"));
        UsdCadRates.RateTable rates = new UsdCadRates.RateTable(firstHalfOnly);

        assertThatThrownBy(() -> rates.annualAverageCadPerUsd(2025))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Bank of Canada USD/CAD rates for 2025 are incomplete (2025-01-02 to 2025-06-30)");
    }

    @Test
    void annualAverageIsTheMeanOfTheYearsDailyRates() {
        when(repository.findByBaseCurrencyAndQuoteCurrencyAndEffectiveDateAfterOrderByEffectiveDateAsc(any(), any(), any()))
                .thenReturn(List.of());
        UsdCadRates.RateTable rates = new UsdCadRates(repository).load();

        BigDecimal average = rates.annualAverageCadPerUsd(2024);

        // The Bank of Canada's published 2024 annual average is 1.3698.
        assertThat(average).isEqualByComparingTo("1.3698");
    }
}
