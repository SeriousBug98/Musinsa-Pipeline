package com.musinsa.processor.repository;

import com.musinsa.processor.domain.BrandRanking;
import com.musinsa.processor.dto.RankRawDto;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BrandRankingRepository extends JpaRepository<BrandRanking, Long> {

    /**
     * rank_change 집계: 최근 2주의 순위 수준이 그 전 2주보다 얼마나 올랐는가 (로그 비율).
     * - 값 = median(-ln(rank), 최근 0~13일) − median(-ln(rank), 14~27일 전). 순위가 절반이 되면 +ln2
     * - 기간별 중앙값이라 며칠짜리 출렁임에 흔들리지 않는다. 이전 방식(7일 감쇠 WLS 기울기)은 상위 50개 중
     *   4일 뒤에도 남는 브랜드가 4개뿐이라 추세를 재지 못했다 (2026-12-22 분석)
     * - 수집 1회분(collected_at)마다 리스트 하위 rankTailTrim 비율 제외: 무신사 API 는 리스트 끝에
     *   점수 없는 브랜드를 임의 순서로 붙인다 (평소 1위 브랜드가 609위로 찍힘). 원본은 보존.
     * - 하루 med_rank(중앙값)로 수집 횟수 차이를 없앤다
     * - 두 구간 각각 관측일 minRankDays 미만 브랜드는 제외(HAVING)
     *
     * 컬럼 alias 는 RankRawDto getter 명과 매핑되도록 따옴표로 camelCase 보존.
     */
    @Query(value = """
            WITH snap AS (
                SELECT
                    brand_id,
                    collected_at,
                    rank,
                    COUNT(*) OVER (PARTITION BY collected_at)              AS n
                FROM brand_rankings
                WHERE collected_at >= date_trunc('day', NOW()) - INTERVAL '27 days'
            ),
            daily AS (
                SELECT
                    brand_id,
                    date_trunc('day', collected_at)
                        >= date_trunc('day', NOW()) - INTERVAL '13 days'   AS is_recent,
                    -ln(percentile_cont(0.5) WITHIN GROUP (ORDER BY rank)) AS y
                FROM snap
                WHERE rank <= n * (1 - :rankTailTrim)
                GROUP BY brand_id, date_trunc('day', collected_at)
            )
            SELECT
                brand_id                                                               AS "brandId",
                percentile_cont(0.5) WITHIN GROUP (ORDER BY y) FILTER (WHERE is_recent)
                    - percentile_cont(0.5) WITHIN GROUP (ORDER BY y) FILTER (WHERE NOT is_recent)
                                                                                       AS "rankChange",
                count(*)                                                               AS "daysObserved"
            FROM daily
            GROUP BY brand_id
            HAVING count(*) FILTER (WHERE is_recent) >= :minRankDays
               AND count(*) FILTER (WHERE NOT is_recent) >= :minRankDays
            """, nativeQuery = true)
    List<RankRawDto> aggregateRankChange(
            @Param("minRankDays") int minRankDays,
            @Param("rankTailTrim") double rankTailTrim);
}
