package com.transactionapi.dto;

import com.transactionapi.constants.AssetType;
import com.transactionapi.constants.Currency;
import com.transactionapi.constants.TradeDirection;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/**
 * Optional tax report filters. Fields combine with AND, values within a field with OR, and a null or
 * empty value means no filter on that field, so no filters at all means every closed trade.
 * <ul>
 *   <li>{@code taxYear}: the calendar year of each trade's close date; null means all years.</li>
 *   <li>Accounts work like the trade list: the selection is {@code accountIds} plus, when
 *       {@code includeUnassigned} is true, trades with no account. An empty selection means every
 *       account and unassigned trades too.</li>
 * </ul>
 */
public record TaxReportFilters(
        Integer taxYear,
        @Size(max = 100) List<UUID> accountIds,
        Boolean includeUnassigned,
        @Size(max = 100) List<@Size(max = 12) String> symbols,
        @Size(max = 10) List<AssetType> assetTypes,
        @Size(max = 10) List<Currency> currencies,
        @Size(max = 10) List<TradeDirection> directions
) {
}
