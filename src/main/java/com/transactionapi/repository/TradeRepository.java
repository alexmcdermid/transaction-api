package com.transactionapi.repository;

import com.transactionapi.model.Trade;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TradeRepository extends JpaRepository<Trade, UUID>, JpaSpecificationExecutor<Trade> {

    @Query("select t from Trade t where t.userId = :userId order by t.closedAt desc, t.createdAt desc")
    List<Trade> findAllForUser(@Param("userId") String userId);

    Page<Trade> findByUserId(String userId, Pageable pageable);

    Page<Trade> findByUserIdAndClosedAtBetween(
            String userId,
            LocalDate start,
            LocalDate end,
            Pageable pageable
    );

    Page<Trade> findByUserIdAndClosedAt(
            String userId,
            LocalDate closedAt,
            Pageable pageable
    );

    List<Trade> findByUserIdAndClosedAtBetweenOrderByClosedAtDesc(String userId, LocalDate start, LocalDate end);

    @Query("""
            select t from Trade t
            where t.userId = :userId
              and t.marginRate > 0
              and t.openedAt < :endExclusive
              and t.closedAt > :startInclusive
            """)
    List<Trade> findMarginTradesHeldDuring(
            @Param("userId") String userId,
            @Param("startInclusive") LocalDate startInclusive,
            @Param("endExclusive") LocalDate endExclusive
    );

    Optional<Trade> findByIdAndUserId(UUID id, String userId);

    /** Repurchase review candidates: every account, no report filters, inclusive open-date window. */
    List<Trade> findByUserIdAndSymbolInAndOpenedAtBetween(
            String userId,
            Collection<String> symbols,
            LocalDate openedFrom,
            LocalDate openedThrough
    );

    @Query("""
            select extract(year from t.closedAt) as taxYear, t.symbol as symbol, count(t) as closedTradeCount
            from Trade t
            where t.userId = :userId
            group by extract(year from t.closedAt), t.symbol
            """)
    List<TaxYearSymbolTradeCountProjection> countClosedTradesByTaxYearAndSymbol(@Param("userId") String userId);

    // Row locks taken in id order, so overlapping bulk moves queue up instead of each reading stale dates.
    // Native SQL because Hibernate renders a JPA write lock as Postgres' FOR NO KEY UPDATE, which H2 rejects.
    @Query(value = """
        select t.*
        from trades t
        where t.id in (:ids)
          and t.user_id = :userId
        order by t.id
        for update
        """, nativeQuery = true)
    List<Trade> findByIdInAndUserIdLockedForUpdate(@Param("ids") Collection<UUID> ids, @Param("userId") String userId);

    @Query("select count(t) from Trade t where t.userId = :userId")
    int countByUserId(@Param("userId") String userId);

    @Query("select count(t) from Trade t where t.userId = :userId and t.closedAt >= :startDate and t.closedAt < :endDate")
    int countByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query("select count(distinct t.closedAt) from Trade t where t.userId = :userId")
    int countTradedDaysByUserId(@Param("userId") String userId);

    @Query("select count(distinct t.closedAt) from Trade t where t.userId = :userId and t.closedAt >= :startDate and t.closedAt < :endDate")
    int countTradedDaysByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        select max(closed_at)
        from trades
        where user_id = :userId
        """, nativeQuery = true)
    LocalDate findLatestClosedAtByUserId(@Param("userId") String userId);

    @Query(value = """
        select sum(
            case 
                when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                else realized_pnl
            end
        )
        from trades
        where user_id = :userId
        """, nativeQuery = true)
    BigDecimal sumPnlByUserId(@Param("userId") String userId, @Param("cadToUsd") BigDecimal cadToUsdRate);

    @Query(value = """
        select sum(
            case
                when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                else realized_pnl
            end
        )
        from trades
        where user_id = :userId
          and closed_at >= :startDate
          and closed_at < :endDate
        """, nativeQuery = true)
    BigDecimal sumPnlByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        select sum(
            case
                when t.currency = 'CAD' then t.realized_pnl * CAST(:cadToUsd AS numeric)
                else t.realized_pnl
            end
        )
        from trades t
        left join accounts a on a.id = t.account_id
        where t.user_id = :userId
          and t.closed_at >= :startDate
          and t.closed_at < :endDate
          and (a.id is null or a.tax_free = false)
        """, nativeQuery = true)
    BigDecimal sumTaxablePnlByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        select
            closed_at as period,
            sum(
                case 
                    when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                    else realized_pnl
                end
            ) as pnl,
            count(*) as trades
        from trades
        where user_id = :userId
        group by closed_at
        order by pnl desc
        limit 1
        """, nativeQuery = true)
    DailyAggregateProjection findBestDayByUserId(@Param("userId") String userId, @Param("cadToUsd") BigDecimal cadToUsdRate);

    @Query(value = """
        select
            closed_at as period,
            sum(
                case
                    when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                    else realized_pnl
                end
            ) as pnl,
            count(*) as trades
        from trades
        where user_id = :userId
          and closed_at = :day
        group by closed_at
        limit 1
        """, nativeQuery = true)
    DailyAggregateProjection findDayByUserIdAndDate(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("day") LocalDate day
    );

    @Query(value = """
        select
            closed_at as period,
            sum(
                case
                    when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                    else realized_pnl
                end
            ) as pnl,
            count(*) as trades
        from trades
        where user_id = :userId
          and closed_at >= :startDate
          and closed_at < :endDate
        group by closed_at
        order by pnl desc
        limit 1
        """, nativeQuery = true)
    DailyAggregateProjection findBestDayByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        select
            to_char(closed_at, 'YYYY-MM') as period,
            sum(
                case 
                    when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                    else realized_pnl
                end
            ) as pnl,
            count(*) as trades
        from trades
        where user_id = :userId
        group by to_char(closed_at, 'YYYY-MM')
        order by pnl desc
        limit 1
        """, nativeQuery = true)
    MonthlyAggregateProjection findBestMonthByUserId(@Param("userId") String userId, @Param("cadToUsd") BigDecimal cadToUsdRate);

    @Query(value = """
        select
            to_char(closed_at, 'YYYY-MM') as period,
            sum(
                case
                    when currency = 'CAD' then realized_pnl * CAST(:cadToUsd AS numeric)
                    else realized_pnl
                end
            ) as pnl,
            count(*) as trades
        from trades
        where user_id = :userId
          and closed_at >= :startDate
          and closed_at < :endDate
        group by to_char(closed_at, 'YYYY-MM')
        order by pnl desc
        limit 1
        """, nativeQuery = true)
    MonthlyAggregateProjection findBestMonthByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    @Query(value = """
        select sum(
            case
                when currency = 'CAD' then (
                    entry_price * quantity *
                    case when asset_type = 'OPTION' then 100 else 1 end
                ) * CAST(:cadToUsd AS numeric)
                else entry_price * quantity *
                    case when asset_type = 'OPTION' then 100 else 1 end
            end
        )
        from trades
        where user_id = :userId
        """, nativeQuery = true)
    BigDecimal sumNotionalByUserId(@Param("userId") String userId, @Param("cadToUsd") BigDecimal cadToUsdRate);

    @Query(value = """
        select sum(
            case
                when currency = 'CAD' then (
                    entry_price * quantity *
                    case when asset_type = 'OPTION' then 100 else 1 end
                ) * CAST(:cadToUsd AS numeric)
                else entry_price * quantity *
                    case when asset_type = 'OPTION' then 100 else 1 end
            end
        )
        from trades
        where user_id = :userId
          and closed_at >= :startDate
          and closed_at < :endDate
        """, nativeQuery = true)
    BigDecimal sumNotionalByUserIdAndDateRange(
            @Param("userId") String userId,
            @Param("cadToUsd") BigDecimal cadToUsdRate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    interface DailyAggregateProjection {
        LocalDate getPeriod();
        BigDecimal getPnl();
        Integer getTrades();
    }

    interface MonthlyAggregateProjection {
        String getPeriod();
        BigDecimal getPnl();
        Integer getTrades();
    }

    interface TaxYearSymbolTradeCountProjection {
        Integer getTaxYear();
        String getSymbol();
        Long getClosedTradeCount();
    }
}
