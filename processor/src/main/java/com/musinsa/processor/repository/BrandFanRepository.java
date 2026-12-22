package com.musinsa.processor.repository;

import com.musinsa.processor.domain.BrandFan;
import com.musinsa.processor.dto.FanRawDto;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BrandFanRepository extends JpaRepository<BrandFan, Long> {

    /**
     * fan_growth 집계: 하루 평균 팬수 비율 성장 = LEAST(14일 속도, 최근 fanRecentDays일 속도).
     * - 속도 = (마지막 ln(팬수) − 첫 ln(팬수)) / 두 관측일 사이 일수
     * - 느린 쪽을 쓴다: 14일 동안 컸어도 최근에 멈춘 브랜드는 이후 2주 성장이 작았다 (2026-12-22 분석)
     * - 최근 관측일이 fanRecentMinObs 미만이면 최근 속도는 NULL → LEAST 가 무시해 14일 속도만 쓴다
     * - 하루 med_fan(중앙값)으로 수집 횟수 차이를 없앤다. fan_count > 0 가드로 ln(0) 방지
     * - 관측일 minFanDays 미만 또는 최대 팬수 minFanCount 미만 브랜드는 제외(HAVING)
     */
    @Query(value = """
            WITH daily AS (
                SELECT
                    brand_id,
                    date_trunc('day', collected_at)                            AS d,
                    percentile_cont(0.5) WITHIN GROUP (ORDER BY fan_count)     AS med_fan,
                    ln(percentile_cont(0.5) WITHIN GROUP (ORDER BY fan_count)) AS y,
                    date_trunc('day', collected_at)
                        >= date_trunc('day', NOW()) - :fanRecentDays * INTERVAL '1 day' AS is_recent
                FROM brand_fans
                WHERE collected_at >= date_trunc('day', NOW()) - INTERVAL '13 days'
                  AND fan_count > 0
                GROUP BY brand_id, date_trunc('day', collected_at)
            ),
            speed AS (
                SELECT
                    brand_id,
                    count(*)                                                   AS days_observed,
                    ((array_agg(y ORDER BY d DESC))[1] - (array_agg(y ORDER BY d))[1])
                        / NULLIF(EXTRACT(EPOCH FROM max(d) - min(d)) / 86400.0, 0) AS full_speed,
                    CASE WHEN count(*) FILTER (WHERE is_recent) >= :fanRecentMinObs THEN
                        ((array_agg(y ORDER BY d DESC) FILTER (WHERE is_recent))[1]
                            - (array_agg(y ORDER BY d) FILTER (WHERE is_recent))[1])
                        / NULLIF(EXTRACT(EPOCH FROM max(d) FILTER (WHERE is_recent)
                            - min(d) FILTER (WHERE is_recent)) / 86400.0, 0)
                    END                                                        AS recent_speed
                FROM daily
                GROUP BY brand_id
                HAVING count(*) >= :minFanDays
                   AND max(med_fan) >= :minFanCount
            )
            SELECT
                brand_id                        AS "brandId",
                LEAST(full_speed, recent_speed) AS "fanGrowth",
                days_observed                   AS "daysObserved"
            FROM speed
            """, nativeQuery = true)
    List<FanRawDto> aggregateFanGrowth(
            @Param("minFanDays") int minFanDays,
            @Param("minFanCount") int minFanCount,
            @Param("fanRecentDays") int fanRecentDays,
            @Param("fanRecentMinObs") int fanRecentMinObs);
}
