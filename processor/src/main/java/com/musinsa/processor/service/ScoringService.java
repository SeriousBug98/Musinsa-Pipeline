package com.musinsa.processor.service;

import com.musinsa.processor.config.ScoringConfig;
import com.musinsa.processor.domain.BrandScore;
import com.musinsa.processor.repository.BrandFanRepository;
import com.musinsa.processor.repository.BrandRankingRepository;
import com.musinsa.processor.repository.BrandScoreRepository;
import com.musinsa.processor.repository.BrandSnapMentionRepository;
import com.musinsa.processor.repository.NewProductRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 핵심 스코어링 로직.
 *
 * <pre>
 * ① native SQL 4개로 브랜드별 raw 집계값 조회
 * ② brand_id 기준 병합
 * ③ 지표별 백분위 정규화 (0~100, mid-rank)
 * ④ 결손 지표 중립값 채움 가중합  total = Σ(pct·w) / Σ(w)  (결손은 missingMetricScore 로 채움)
 * ⑤ brand_scores INSERT (append-only)
 * </pre>
 */
@Service
public class ScoringService {

    private static final Logger log = LoggerFactory.getLogger(ScoringService.class);

    private final BrandRankingRepository rankingRepository;
    private final BrandFanRepository fanRepository;
    private final NewProductRepository newProductRepository;
    private final BrandSnapMentionRepository snapMentionRepository;
    private final BrandScoreRepository scoreRepository;
    private final ScoringConfig config;

    public ScoringService(
            BrandRankingRepository rankingRepository,
            BrandFanRepository fanRepository,
            NewProductRepository newProductRepository,
            BrandSnapMentionRepository snapMentionRepository,
            BrandScoreRepository scoreRepository,
            ScoringConfig config) {
        this.rankingRepository = rankingRepository;
        this.fanRepository = fanRepository;
        this.newProductRepository = newProductRepository;
        this.snapMentionRepository = snapMentionRepository;
        this.scoreRepository = scoreRepository;
        this.config = config;
    }

    /** 한 번의 스코어링 run. 반환값은 INSERT 된 brand_scores 행 수. */
    @Transactional
    public int run() {
        LocalDateTime scoredAt = LocalDateTime.now();
        ScoringConfig.Thresholds t = config.thresholds();

        double lambda = config.decayLambda();

        Map<Long, Double> rankChanges = new HashMap<>();
        rankingRepository.aggregateRankChange(t.minRankDays(), t.rankTailTrim()).forEach(r -> {
            if (r.getRankChange() != null) {
                rankChanges.put(r.getBrandId(), r.getRankChange());
            }
        });

        Map<Long, Double> fanGrowths = new HashMap<>();
        fanRepository.aggregateFanGrowth(
                t.minFanDays(), t.minFanCount(), t.fanRecentDays(), t.fanRecentMinObs()).forEach(r -> {
            if (r.getFanGrowth() != null) {
                fanGrowths.put(r.getBrandId(), r.getFanGrowth());
            }
        });

        Map<Long, Double> soldoutRaws = new HashMap<>();
        newProductRepository.aggregateSoldoutSpeed(t.soldoutHoldHours(), t.soldoutShrinkage(), t.minProductCount())
                .forEach(r -> {
                    if (r.getSoldoutRaw() != null) {
                        soldoutRaws.put(r.getBrandId(), r.getSoldoutRaw());
                    }
                });

        Map<Long, Double> snapSlopes = new HashMap<>();
        snapMentionRepository.aggregateSnapBuzz(t.minSnapDays(), lambda).forEach(r -> {
            if (r.getSnapSlope() != null) {
                snapSlopes.put(r.getBrandId(), r.getSnapSlope());
            }
        });

        Map<Long, Double> reviewRaws = new HashMap<>();
        newProductRepository.aggregateReviewVelocity(t.reviewHoldHours(), t.reviewShrinkage(), t.minProductCount()).forEach(r -> {
            if (r.getReviewVelocityRaw() != null) {
                reviewRaws.put(r.getBrandId(), r.getReviewVelocityRaw());
            }
        });

        List<BrandScore> scores = compute(rankChanges, fanGrowths, soldoutRaws, snapSlopes, reviewRaws, scoredAt);
        scoreRepository.saveAll(scores);

        log.info("scoring run done: rank={}, fan={}, soldout={}, snap={}, review={}, inserted={}",
                rankChanges.size(), fanGrowths.size(), soldoutRaws.size(), snapSlopes.size(), reviewRaws.size(), scores.size());
        return scores.size();
    }

    /**
     * 순수 계산부 (DB 비의존, 단위 테스트 가능).
     * 입력 맵의 key 는 brand_id, value 는 각 지표의 raw 값.
     * 결손 지표는 scoring.missing-metric-score 로 채워 가중 평균한다.
     */
    public List<BrandScore> compute(
            Map<Long, Double> rankChanges,
            Map<Long, Double> fanGrowths,
            Map<Long, Double> soldoutRaws,
            Map<Long, Double> snapSlopes,
            Map<Long, Double> reviewRaws,
            LocalDateTime scoredAt) {

        Map<Long, Double> rankPct = toPercentiles(rankChanges);
        Map<Long, Double> fanPct = toPercentiles(fanGrowths);
        Map<Long, Double> soldoutPct = toPercentiles(soldoutRaws);
        Map<Long, Double> snapPct = toPercentiles(snapSlopes);
        Map<Long, Double> reviewPct = toPercentiles(reviewRaws);

        ScoringConfig.Weights w = config.weights();

        Set<Long> candidates = new LinkedHashSet<>();
        candidates.addAll(rankChanges.keySet());
        candidates.addAll(fanGrowths.keySet());
        candidates.addAll(soldoutRaws.keySet());
        candidates.addAll(snapSlopes.keySet());
        candidates.addAll(reviewRaws.keySet());

        List<BrandScore> result = new ArrayList<>();
        for (Long brandId : candidates) {
            Double rp = rankPct.get(brandId);
            Double fp = fanPct.get(brandId);
            Double sp = soldoutPct.get(brandId);
            Double np = snapPct.get(brandId);
            Double rvp = reviewPct.get(brandId);

            // 지표가 하나도 없으면 신뢰도 없는 점수 → INSERT 안 함
            if (rp == null && fp == null && sp == null && np == null && rvp == null) {
                continue;
            }

            // 결손 지표는 중립값으로 채운다 — 근거가 적은 브랜드의 총점을 중간 쪽으로 수축시켜
            // 지표 1개의 높은 백분위가 그대로 총점이 되는 것을 막는다. 분모는 항상 가중치 전체 합.
            double neutral = config.missingMetricScore();
            double weightedSum =
                    orNeutral(rp, neutral) * w.rank()
                    + orNeutral(fp, neutral) * w.fan()
                    + orNeutral(sp, neutral) * w.soldout()
                    + orNeutral(np, neutral) * w.snap()
                    + orNeutral(rvp, neutral) * w.reviewVelocity();
            double weightTotal = w.rank() + w.fan() + w.soldout() + w.snap() + w.reviewVelocity();
            double total = weightTotal > 0 ? weightedSum / weightTotal : 0.0;

            // 결손 지표의 per-metric 점수는 NOT NULL 컬럼이므로 0.00 으로 저장.
            // (mid-rank 백분위 최소값은 0.5/n*100 > 0 이므로 0.00 = "지표 없음")
            result.add(new BrandScore(
                    brandId,
                    score(rp),
                    score(fp),
                    score(sp),
                    score(np),
                    score(rvp),
                    score(total),
                    scoredAt));
        }
        return result;
    }

    /**
     * 모집단 내 mid-rank 백분위(0~100). O(n log n).
     * pct = (lo + (hi-lo)/2.0 + 0.5) / n * 100. 동점은 인덱스 구간으로 처리하여
     * double == 비교를 사용하지 않으므로 부동소수점 오판 위험이 없다.
     */
    private static Map<Long, Double> toPercentiles(Map<Long, Double> values) {
        Map<Long, Double> out = new HashMap<>();
        int n = values.size();
        if (n == 0) {
            return out;
        }

        // 값 기준 오름차순 정렬
        List<Map.Entry<Long, Double>> sorted = new ArrayList<>(values.entrySet());
        sorted.sort(Comparator.comparingDouble(Map.Entry::getValue));

        // 동점 구간 [lo, hi] 을 한 번의 순회로 계산
        int i = 0;
        while (i < n) {
            double v = sorted.get(i).getValue();
            int lo = i;
            // 같은 값이 이어지는 구간 끝 탐색
            while (i < n && sorted.get(i).getValue() == v) {
                i++;
            }
            int hi = i - 1; // 동점 구간: [lo, hi]
            double pct = (lo + (hi - lo) / 2.0 + 0.5) / n * 100.0;
            for (int j = lo; j <= hi; j++) {
                out.put(sorted.get(j).getKey(), pct);
            }
        }
        return out;
    }

    private static double orNeutral(Double v, double neutral) {
        return v != null ? v : neutral;
    }

    /** [0,100] 클램프 후 소수 2자리 반올림. null 은 0.00 으로. */
    private static BigDecimal score(Double v) {
        double d = v == null ? 0.0 : Math.max(0.0, Math.min(100.0, v));
        return BigDecimal.valueOf(d).setScale(2, RoundingMode.HALF_UP);
    }
}
