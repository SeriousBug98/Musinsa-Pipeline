package com.musinsa.processor.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.musinsa.processor.config.ScoringConfig;
import com.musinsa.processor.domain.BrandScore;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * compute() 순수 단위 테스트 — DB 불필요.
 * 백분위(mid-rank), 결손 지표 중립값 채움 가중합, 결손 지표 0.00 저장, 반올림을 검증한다.
 */
class ScoringServiceTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 6, 3, 1, 0);

    private ScoringService service() {
        ScoringConfig config = new ScoringConfig(
                new ScoringConfig.Weights(0.45, 0.35, 0.20, 0.20, 0.15),
                new ScoringConfig.Thresholds(500, 3, 4, 24, 5.0, 3, 24, 5.0, 0.15, 3, 5, 3),
                0.231,   // decayLambda — 단위 테스트는 compute()만 호출하므로 실제 사용 안 됨
                20,
                50.0);   // missingMetricScore
        return new ScoringService(null, null, null, null, null, config);
    }

    private BrandScore byBrand(List<BrandScore> scores, long brandId) {
        return scores.stream()
                .filter(s -> s.getBrandId() == brandId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("brand " + brandId + " not scored"));
    }

    @Test
    void singletonMetricGetsMidRank50AndNeutralFillKeeps50() {
        List<BrandScore> scores = service().compute(
                Map.of(1L, 0.5), Map.of(), Map.of(), Map.of(), Map.of(), AT);

        BrandScore s = byBrand(scores, 1L);
        // 단일 모집단 mid-rank = (0 + 0.5*1)/1*100 = 50
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("50.00");
        assertThat(s.getFanGrowthScore()).isEqualByComparingTo("0.00");
        assertThat(s.getSoldoutSpeedScore()).isEqualByComparingTo("0.00");
        // 결손 4개는 중립 50 → (50*0.45 + 50*0.90)/1.35 = 50
        assertThat(s.getTotalScore()).isEqualByComparingTo("50.00");
        assertThat(s.getScoredAt()).isEqualTo(AT);
    }

    @Test
    void fillsNeutralWhenSoldoutMissing() {
        // rank: brand2 = 중앙값 → 50, fan: brand2 = 상위 → 75, soldout/snap/review 없음
        List<BrandScore> scores = service().compute(
                Map.of(1L, 10.0, 2L, 20.0, 3L, 30.0),
                Map.of(2L, 5.0, 4L, 1.0),
                Map.of(),
                Map.of(),
                Map.of(),
                AT);

        BrandScore s = byBrand(scores, 2L);
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("50.00");
        assertThat(s.getFanGrowthScore()).isEqualByComparingTo("75.00");
        assertThat(s.getSoldoutSpeedScore()).isEqualByComparingTo("0.00");
        // (50*0.45 + 75*0.35 + 50*(0.20+0.20+0.15)) / 1.35 = 76.25/1.35 = 56.481... → 56.48
        assertThat(s.getTotalScore()).isEqualByComparingTo("56.48");
    }

    @Test
    void weightsAllThreePresent() {
        List<BrandScore> scores = service().compute(
                Map.of(1L, 10.0, 2L, 20.0, 3L, 30.0),
                Map.of(2L, 5.0, 4L, 1.0),
                Map.of(2L, 9.0, 5L, 1.0),
                Map.of(),
                Map.of(),
                AT);

        BrandScore s = byBrand(scores, 2L);
        assertThat(s.getSoldoutSpeedScore()).isEqualByComparingTo("75.00");
        // (50*0.45 + 75*0.35 + 75*0.20 + 50*(0.20+0.15)) / 1.35 = 81.25/1.35 = 60.185... → 60.19
        assertThat(s.getTotalScore()).isEqualByComparingTo("60.19");
    }

    @Test
    void unionOfAllBrandsIsScored() {
        List<BrandScore> scores = service().compute(
                Map.of(1L, 1.0),
                Map.of(2L, 1.0),
                Map.of(3L, 1.0),
                Map.of(),
                Map.of(),
                AT);
        assertThat(scores).hasSize(3);
        assertThat(scores.stream().map(BrandScore::getBrandId))
                .containsExactlyInAnyOrder(1L, 2L, 3L);
    }

    @Test
    void snapBuzzContributesToTotalWithNeutralFill() {
        // brand1: rank=50(유일), snap=75(상위). fan/soldout/review 결손 → 50.
        List<BrandScore> scores = service().compute(
                Map.of(1L, 1.0),
                Map.of(),
                Map.of(),
                Map.of(1L, 5.0, 2L, 1.0),  // brand1=상위(75점), brand2=하위(25점)
                Map.of(),
                AT);

        BrandScore s = byBrand(scores, 1L);
        assertThat(s.getSnapBuzzScore()).isEqualByComparingTo("75.00");
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("50.00");
        assertThat(s.getFanGrowthScore()).isEqualByComparingTo("0.00");
        assertThat(s.getSoldoutSpeedScore()).isEqualByComparingTo("0.00");
        // (50*0.45 + 75*0.20 + 50*(0.35+0.20+0.15)) / 1.35 = 72.5/1.35 = 53.703... → 53.70
        assertThat(s.getTotalScore()).isEqualByComparingTo("53.70");
    }

    @Test
    void snapOnlyBrandGetsZeroOnOtherMetrics() {
        // snap 데이터만 있는 브랜드 → 나머지 점수 0.00, total = 전부 50 → 50
        List<BrandScore> scores = service().compute(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(10L, 1.0),
                Map.of(),
                AT);

        BrandScore s = byBrand(scores, 10L);
        assertThat(s.getSnapBuzzScore()).isEqualByComparingTo("50.00");
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("0.00");
        assertThat(s.getTotalScore()).isEqualByComparingTo("50.00");
    }

    @Test
    void reviewVelocityContributesToTotalWithNeutralFill() {
        // brand1: review=75(상위). 나머지 4개 결손 → 50.
        List<BrandScore> scores = service().compute(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(1L, 5.0, 2L, 1.0),  // brand1=상위(75점), brand2=하위(25점)
                AT);

        BrandScore s = byBrand(scores, 1L);
        assertThat(s.getReviewVelocityScore()).isEqualByComparingTo("75.00");
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("0.00");
        assertThat(s.getSnapBuzzScore()).isEqualByComparingTo("0.00");
        // (75*0.15 + 50*1.20) / 1.35 = 71.25/1.35 = 52.777... → 52.78
        assertThat(s.getTotalScore()).isEqualByComparingTo("52.78");
    }

    @Test
    void singleHighMetricIsShrunkTowardNeutral() {
        // 지표 1개만 높은 브랜드가 그 백분위를 그대로 총점으로 받지 않는다 (리더보드 버그의 핵심 케이스)
        List<BrandScore> scores = service().compute(
                Map.of(1L, 5.0, 2L, 1.0), Map.of(), Map.of(), Map.of(), Map.of(), AT);

        BrandScore s = byBrand(scores, 1L);
        assertThat(s.getRankChangeScore()).isEqualByComparingTo("75.00");
        // (75*0.45 + 50*0.90) / 1.35 = 78.75/1.35 = 58.333... → 58.33 (기존 방식이면 75.00)
        assertThat(s.getTotalScore()).isEqualByComparingTo("58.33");
    }

    @Test
    void allMetricsPresentIsUnaffectedByNeutralFill() {
        Map<Long, Double> twoBrands = Map.of(1L, 5.0, 2L, 1.0);  // brand1=75점, brand2=25점
        List<BrandScore> scores = service().compute(
                twoBrands, twoBrands, twoBrands, twoBrands, twoBrands, AT);

        assertThat(byBrand(scores, 1L).getTotalScore()).isEqualByComparingTo("75.00");
        assertThat(byBrand(scores, 2L).getTotalScore()).isEqualByComparingTo("25.00");
    }
}
