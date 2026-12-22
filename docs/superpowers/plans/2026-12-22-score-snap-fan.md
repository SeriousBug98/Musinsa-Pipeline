# 스냅 총점 제외 + 팬 성장 멈춤 반영 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 이후 성과를 맞히지 못한 스냅 지표를 총점에서 빼고, 최근에 멈춘 브랜드의 팬 성장 점수를 낮춘다.

**Architecture:** `BrandFanRepository.aggregateFanGrowth`의 native SQL을 감쇠 WLS 기울기에서 `LEAST(14일 속도, 최근 5일 속도)`로 바꾼다. 스냅은 `application.yml`의 가중치만 0으로 바꾸고 집계·저장은 유지한다. 대시보드의 근거 개수에서 스냅을 뺀다.

**Tech Stack:** Java 21 / Spring Boot 3.5 / Spring Data JPA native query (PostgreSQL), Testcontainers, Grafana dashboard JSON

**Spec:** `docs/superpowers/specs/2026-12-22-score-snap-fan-design.md`

## Global Constraints

- 가중치: rank 0.425 / fan 0.425 / soldout 0.10 / snap 0 / review-velocity 0.05 (합 1).
- 새 임계값: `fan-recent-days: 5`, `fan-recent-min-obs: 3`. 하드코딩 금지 — `ScoringConfig.Thresholds`로 주입.
- 기존 조건 유지: `min-fan-days: 4`, `min-fan-count: 500`(창 안의 최대 팬수 기준).
- Native query 컬럼 alias는 따옴표로 camelCase 보존(`AS "brandId"`).
- `ScoringService.compute()` 계산식과 DB 스키마는 바꾸지 않는다.
- 테스트는 운영 DB 접속정보 없이 돌린다 → `env -u DB_USER -u DB_PASSWORD ./gradlew ...`. Docker가 켜져 있어야 리포지토리 테스트가 건너뛰어지지 않는다.
- `CLAUDE.md`, `processor/CLAUDE.md`는 gitignore 대상이다. 디스크에서만 고치고 커밋하지 않는다.
- 작업 브랜치 `scoring-snap-fan`. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. push는 사용자 확인 후에 한다.

---

### Task 1: 팬 성장을 14일·최근 5일 속도 중 느린 쪽으로 바꾸기

**Files:**
- Create: `processor/src/test/java/com/musinsa/processor/repository/BrandFanRepositoryTest.java`
- Modify: `processor/src/main/java/com/musinsa/processor/repository/BrandFanRepository.java`
- Modify: `processor/src/main/java/com/musinsa/processor/dto/FanRawDto.java`
- Modify: `processor/src/main/java/com/musinsa/processor/config/ScoringConfig.java`
- Modify: `processor/src/main/java/com/musinsa/processor/service/ScoringService.java`
- Modify: `processor/src/main/resources/application.yml`
- Modify: `processor/src/test/java/com/musinsa/processor/service/ScoringServiceTest.java:23`

**Interfaces:**
- Produces: `List<FanRawDto> aggregateFanGrowth(int minFanDays, int minFanCount, int fanRecentDays, int fanRecentMinObs)`, `Double FanRawDto.getFanGrowth()`, `ScoringConfig.Thresholds`의 마지막 두 컴포넌트 `int fanRecentDays, int fanRecentMinObs`.

- [ ] **Step 1: 실패하는 테스트를 쓴다**

`BrandFanRepositoryTest.java`:

```java
package com.musinsa.processor.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.musinsa.processor.dto.FanRawDto;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/** fan_growth 집계 native SQL 테스트 — 일회용 PostgreSQL 컨테이너 (NewProductRepositoryTest 와 같은 방식). */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class BrandFanRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../db/init.sql"), "/docker-entrypoint-initdb.d/init.sql");

    private static final double BASE = 100_000;

    @Autowired
    private BrandFanRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void steadyGrowthReturnsDailyRate() {
        long steady = brand("steady");
        for (int day = 0; day <= 13; day++) {
            fans(steady, day, BASE * Math.exp(0.01 * (13 - day)));
        }

        assertThat(growth().get(steady)).isCloseTo(0.01, within(1e-4));
    }

    /** 초반에 크게 늘었어도 최근 5일 동안 멈췄으면 성장 중이 아니다. */
    @Test
    void stalledBrandGetsRecentSpeed() {
        long stalled = brand("stalled");
        for (int day = 6; day <= 13; day++) {
            fans(stalled, day, BASE * Math.exp(0.05 * (13 - day)));
        }
        for (int day = 0; day <= 5; day++) {
            fans(stalled, day, BASE * 1.5);
        }

        assertThat(growth().get(stalled)).isCloseTo(0.0, within(1e-9));
    }

    /** 최근 며칠만 급등한 브랜드는 14일 평균 속도(더 느린 쪽)를 받는다. */
    @Test
    void recentSpikeGetsFullWindowSpeed() {
        long spike = brand("spike");
        for (int day = 5; day <= 13; day++) {
            fans(spike, day, BASE);
        }
        for (int day = 0; day <= 4; day++) {
            fans(spike, day, BASE * Math.exp(0.05 * (5 - day)));
        }

        assertThat(growth().get(spike)).isCloseTo(0.25 / 13, within(1e-4));
    }

    /** 최근 수집이 2일뿐이면 최근 속도를 믿지 않고 14일 속도를 쓴다. */
    @Test
    void sparseRecentDaysFallBackToFullWindowSpeed() {
        long sparse = brand("sparse");
        for (int day = 6; day <= 13; day++) {
            fans(sparse, day, BASE * Math.exp(0.02 * (13 - day)));
        }
        double plateau = BASE * Math.exp(0.02 * 8);
        fans(sparse, 5, plateau);
        fans(sparse, 4, plateau);

        assertThat(growth().get(sparse)).isCloseTo(0.16 / 9, within(1e-4));
    }

    @Test
    void excludesTooFewDaysAndTooFewFans() {
        long fewDays = brand("few-days");
        for (int day = 0; day <= 2; day++) {
            fans(fewDays, day, BASE);
        }
        long fewFans = brand("few-fans");
        for (int day = 0; day <= 13; day++) {
            fans(fewFans, day, 499);
        }

        assertThat(growth()).doesNotContainKeys(fewDays, fewFans);
    }

    private Map<Long, Double> growth() {
        return repository.aggregateFanGrowth(4, 500, 5, 3).stream()
                .collect(Collectors.toMap(FanRawDto::getBrandId, FanRawDto::getFanGrowth));
    }

    private long brand(String code) {
        return jdbc.queryForObject(
                "INSERT INTO brands (musinsa_brand_id, name, joined_at) VALUES (?, ?, NOW()) RETURNING id",
                Long.class, code, code);
    }

    /** daysAgo 일 전 자정에 수집된 팬수. */
    private void fans(long brandId, int daysAgo, double count) {
        jdbc.update("""
                INSERT INTO brand_fans (brand_id, fan_count, collected_at)
                VALUES (?, ?, date_trunc('day', NOW()) - ? * INTERVAL '1 day')
                """, brandId, (int) Math.round(count), daysAgo);
    }
}
```

- [ ] **Step 2: 실패를 확인한다**

Run (`processor/`에서): `env -u DB_USER -u DB_PASSWORD ./gradlew test --tests "*BrandFanRepositoryTest"`
Expected: 컴파일 실패 — `getFanGrowth()`가 없고 `aggregateFanGrowth`의 인자가 맞지 않음.

- [ ] **Step 3: 구현한다**

`FanRawDto.java`: `Double getFanSlope();` → `Double getFanGrowth();`

`BrandFanRepository.java`의 Javadoc·쿼리·메서드:

```java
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
```

`ScoringConfig.Thresholds`: 마지막 `int minProductCount` 뒤에 `int fanRecentDays, int fanRecentMinObs` 추가.

`ScoringService.java`: `fanSlopes` → `fanGrowths`(파일 전체), 호출부는

```java
        fanRepository.aggregateFanGrowth(
                t.minFanDays(), t.minFanCount(), t.fanRecentDays(), t.fanRecentMinObs()).forEach(r -> {
            if (r.getFanGrowth() != null) {
                fanGrowths.put(r.getBrandId(), r.getFanGrowth());
            }
        });
```

`application.yml`의 `min-fan-days` 아래:

```yaml
    fan-recent-days: 5        # fan_growth: 14일 속도와 최근 5일 속도 중 느린 쪽 — 최근에 멈춘 브랜드를 내린다 (2026-12-22 분석)
    fan-recent-min-obs: 3     # fan_growth: 최근 관측이 이보다 적으면 14일 속도만 사용
```

`decay-lambda` 주석 끝에 ` — snap_buzz 만 사용`을 붙인다.

`ScoringServiceTest.java:23`: `new ScoringConfig.Thresholds(500, 3, 4, 24, 5.0, 3, 24, 5.0, 0.15, 3, 5, 3)`

- [ ] **Step 4: 통과를 확인한다**

Run: `env -u DB_USER -u DB_PASSWORD ./gradlew test`
Expected: BUILD SUCCESSFUL. `BrandFanRepositoryTest` 5개가 skipped가 아니라 passed인지 `build/test-results/test/*.xml`에서 확인한다.

- [ ] **Step 5: 커밋**

```bash
git add processor/src && git commit -m "fix(processor): 팬 성장을 14일·최근 5일 속도 중 느린 쪽으로 계산"
```

### Task 2: 스냅을 총점과 근거 개수에서 빼기

**Files:**
- Modify: `processor/src/main/resources/application.yml` (`scoring.weights`)
- Modify: `grafana/dashboards/musinsa-trends.json` (신흥·핫 리더보드 쿼리)
- Modify (디스크만): `processor/CLAUDE.md`, `CLAUDE.md`

**Interfaces:**
- Consumes: Task 1의 `fan-recent-days`, `fan-recent-min-obs` 설정(문서 설명용).

- [ ] **Step 1: 가중치를 바꾼다**

```yaml
  weights:                # 합 = 1 (설정값이 곧 실제 비중). 이후 2주 성과를 맞히는지로 정함 — 2026-12-22 분석
    rank: 0.425           # 최근 2주 vs 이전 2주 순위 수준 — 대부분의 브랜드에 있음. 플랫폼 노출 영향을 받는 2차 지표
    fan: 0.425            # 팬수 비율 성장 — 5개 중 가장 안정적이고 이후 성장과 상관이 가장 높음
    soldout: 0.10         # 직접 수요 신호지만, 수집 중 실제 품절이 확인되는 브랜드가 아직 몇 개뿐
    snap: 0               # 이후 팬·순위와 상관이 없어 총점에서 제외. 점수는 참고용으로 계속 저장
    review-velocity: 0.05 # 리뷰 증가 속도 — 적립금 인센티브로 noisy, 증가가 있는 브랜드도 몇 개뿐. 보조 확인 신호
```

- [ ] **Step 2: 대시보드 근거 개수에서 스냅을 뺀다**

레포 루트에서:

```bash
python3 - <<'PY'
p = 'grafana/dashboards/musinsa-trends.json'
s = open(p, encoding='utf-8').read()
old = '(bs.snap_buzz_score > 0)::int + '
assert s.count(old) == 2, s.count(old)
open(p, 'w', encoding='utf-8').write(s.replace(old, ''))
PY
python3 -m json.tool grafana/dashboards/musinsa-trends.json > /dev/null && git diff --stat
```

Expected: JSON 오류 없음, 대시보드 파일에서 2줄 변경.

- [ ] **Step 3: 로컬 문서를 고친다 (커밋 안 함)**

`processor/CLAUDE.md`: 지표 제목의 가중치(rank 0.425, fan 0.425, snap 0 — 총점 제외·참고용 저장), fan_growth 설명을 `LEAST(14일 속도, 최근 5일 속도)`로 교체. 루트 `CLAUDE.md` "스코어링 요약"에 스냅이 총점에서 빠졌다고 적는다.

- [ ] **Step 4: 전체 테스트와 설정 바인딩을 확인한다**

Run: `env -u DB_USER -u DB_PASSWORD ./gradlew test bootJar`
Expected: BUILD SUCCESSFUL.

일회용 PostgreSQL(`db/init.sql` 적용)에 jar를 `--spring.profiles.active=batch`로 1회 실행한다.
Expected: exit 0, 로그에 `scoring run done: rank=0, fan=0, ... inserted=0`.

- [ ] **Step 5: 커밋**

```bash
git add processor/src/main/resources/application.yml grafana/dashboards/musinsa-trends.json
git commit -m "fix(processor): 스냅을 총점과 근거 개수에서 제외"
```

### 배포 (사용자 확인 후)

1. `main`에 병합하고 push한다.
2. 사용자가 Grafana Cloud에 `musinsa-trends.json`을 import한다.
3. 다음 processor 실행 뒤 신흥·핫 상위 15개가 스펙의 예상(12/15, 13/15 유지)과 크게 다르지 않은지 읽기 전용으로 확인한다.
