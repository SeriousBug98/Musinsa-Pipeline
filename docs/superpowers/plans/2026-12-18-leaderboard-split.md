# 리더보드 개선 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 근거가 적은 브랜드가 점수 상위를 차지하지 않게 하고, 리더보드를 신흥과 핫으로 나누며, 운영자가 지정한 브랜드를 화면에서 숨긴다.

**Architecture:** processor `compute()`에서 결손 지표를 중립값(50)으로 채운다. `brands.is_excluded` 컬럼은 크롤러 brand_list가 `excluded_brands.yaml`과 일치시킨다. Grafana 리더보드를 팬수 기준 두 패널로 나누고, 두 패널 모두 추적·제외 브랜드를 숨긴다.

**Tech Stack:** Java 21 / Spring Boot (processor, JUnit5 + AssertJ), Python 3 / SQLAlchemy 2 (crawler), PostgreSQL (Neon), Grafana 11 대시보드 JSON

**Spec:** `docs/superpowers/specs/2026-12-18-leaderboard-split-design.md`

## Global Constraints

- 중립값: `scoring.missing-metric-score: 50` (`application.yml`). 하드코딩 금지 — `ScoringConfig`로만 주입.
- 지표별 점수 컬럼은 결손 시 `0.00`으로 저장(기존 동작 유지). 지표가 하나도 없는 브랜드는 저장 안 함(기존 동작 유지).
- 경계값: 신흥 = 최신 팬수 `min_fans`(1000) 이상 `hot_fans`(30000) 미만, 핫 = `hot_fans` 이상. Grafana textbox 변수로 둔다.
- 두 리더보드 공통 필터: `NOT b.is_tracked AND NOT b.is_excluded`.
- 제외는 표시 단계에서만 적용한다. 수집·스코어링 코드는 `is_excluded`를 읽지 않는다.
- 추적 목록과 제외 목록이 겹치면 경고 로그를 남기고 추적을 우선한다(`is_excluded = FALSE`).
- `excluded_brands.yaml` 초기 목록: `texx`, `doogiessupplyco`, `unionbrotherhoods`, `manul`.
- 스키마 변경은 `db/init.sql` 수정 + `db/migrations/` 마이그레이션 SQL. processor `Brand` 엔티티는 수정하지 않는다.
- 운영 DB(Neon) 접속정보를 넣은 채로 `./gradlew build/test`를 돌리지 않는다(통합 테스트가 실행됨). 단위 테스트는 `DB_USER` 없이 실행한다.
- 운영 DB 변경, `main` push, Actions 수동 실행, Grafana Cloud 반영은 실행 전에 사용자 확인을 받는다.
- 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

---

### Task 1: processor — 결손 지표 중립값 채움

**Files:**
- Modify: `processor/src/main/java/com/musinsa/processor/config/ScoringConfig.java`
- Modify: `processor/src/main/java/com/musinsa/processor/service/ScoringService.java:119-196` (`compute()`)
- Modify: `processor/src/main/resources/application.yml`
- Test: `processor/src/test/java/com/musinsa/processor/service/ScoringServiceTest.java`
- Modify: `CLAUDE.md` (스코어링 로직 설명 한 줄)

**Interfaces:**
- Produces: `ScoringConfig` 레코드의 마지막 컴포넌트로 `double missingMetricScore`가 추가된다. 생성자 순서: `(Weights weights, Thresholds thresholds, double decayLambda, int risingBrandsLimit, double missingMetricScore)`.

- [ ] **Step 1: 테스트를 새 규칙으로 바꾸고 신규 테스트 2개를 추가한다**

`ScoringServiceTest.java`의 `service()`와 기존 기댓값을 아래처럼 바꾼다. 테스트 가중치 합은 0.45+0.35+0.20+0.20+0.15 = 1.35, 중립값은 50이다.

```java
    private ScoringService service() {
        ScoringConfig config = new ScoringConfig(
                new ScoringConfig.Weights(0.45, 0.35, 0.20, 0.20, 0.15),
                new ScoringConfig.Thresholds(500, 3, 4, 24, 5.0, 3, 24, 5.0),
                0.231,   // decayLambda — 단위 테스트는 compute()만 호출하므로 실제 사용 안 됨
                20,
                50.0);   // missingMetricScore
        return new ScoringService(null, null, null, null, null, config);
    }
```

클래스 Javadoc의 "재정규화 가중합"을 "결손 지표 중립값 채움 가중합"으로 바꾼다. 기존 테스트는 다음과 같이 수정한다(이름·주석·기댓값).

```java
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
```

`unionOfAllBrandsIsScored`는 그대로 둔다. 나머지 세 테스트의 총점 단언과 주석만 바꾼다.

```java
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
```

파일 끝에 신규 테스트 2개를 추가한다.

```java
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
```

- [ ] **Step 2: 테스트가 컴파일 단계에서 실패하는지 확인한다**

Run: `cd processor && env -u DB_USER -u DB_PASSWORD ./gradlew test --tests "com.musinsa.processor.service.ScoringServiceTest"`
Expected: FAIL — `constructor ScoringConfig in record ScoringConfig cannot be applied to given types` (인자 5개 vs 4개)

- [ ] **Step 3: `ScoringConfig`에 필드를 추가한다**

```java
@ConfigurationProperties(prefix = "scoring")
public record ScoringConfig(
        Weights weights,
        Thresholds thresholds,
        double decayLambda,
        int risingBrandsLimit,
        double missingMetricScore) {
```

(`Weights`, `Thresholds` 중첩 레코드는 그대로 둔다.)

- [ ] **Step 4: 테스트가 이번에는 단언에서 실패하는지 확인한다**

Run: `cd processor && env -u DB_USER -u DB_PASSWORD ./gradlew test --tests "com.musinsa.processor.service.ScoringServiceTest"`
Expected: FAIL — `fillsNeutralWhenSoldoutMissing`(기대 56.48, 실제 60.94), `singleHighMetricIsShrunkTowardNeutral`(기대 58.33, 실제 75.00) 등. `allMetricsPresentIsUnaffectedByNeutralFill`, `unionOfAllBrandsIsScored`, `singletonMetric...`, `snapOnly...`는 통과.

- [ ] **Step 5: `compute()`의 가중합 부분을 중립값 채움으로 바꾼다**

`ScoringService.compute()`에서 `double weightedSum = 0.0;`부터 `double total = ...;`까지와 그 아래 주석을 다음으로 교체한다.

```java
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
```

같은 클래스의 `score()` 메서드 위에 헬퍼를 추가한다.

```java
    private static double orNeutral(Double v, double neutral) {
        return v != null ? v : neutral;
    }
```

`compute()` Javadoc의 "입력 맵의 key 는 brand_id, value 는 각 지표의 raw 값." 아래에 한 줄 추가: `결손 지표는 scoring.missing-metric-score 로 채워 가중 평균한다.`

- [ ] **Step 6: `application.yml`에 설정을 추가한다**

`scoring:` 아래 `rising-brands-limit: 20` 다음 줄에 추가한다.

```yaml
  missing-metric-score: 50    # 결손 지표 중립값 — 지표 1~2개 브랜드가 그 백분위만으로 상위를 차지하지 않게 수축
```

`weights.review-velocity` 줄 주석의 `compute()가 재정규화`는 `compute()가 가중치 합으로 나눔`으로 바꾼다.

- [ ] **Step 7: 테스트와 빌드가 통과하는지 확인한다**

Run: `cd processor && env -u DB_USER -u DB_PASSWORD ./gradlew build`
Expected: BUILD SUCCESSFUL, `ScoringServiceTest` 9개 통과. `ScoringServiceIntegrationTest`는 `DB_USER`가 없어 건너뜀.

- [ ] **Step 8: `CLAUDE.md`의 스코어링 설명을 고친다**

`5개 지표를 Native SQL로 집계 → ...` 문단을 다음으로 교체한다.

```markdown
5개 지표를 Native SQL로 집계 → `toPercentiles()`로 0~100 백분위 정규화 → 가중 평균. 결손 지표는 `scoring.missing-metric-score`(50)로 채우고 가중치 전체 합으로 나눈다 — 지표 1~2개뿐인 브랜드가 그 백분위만으로 상위를 차지하지 않게 하기 위함 (2026-12-18, 이전 방식은 결손 지표를 분모에서 제외). 지표별 점수 컬럼의 0.00 = 지표 없음.
```

- [ ] **Step 9: 커밋**

```bash
git add processor/src/main/java/com/musinsa/processor/config/ScoringConfig.java \
        processor/src/main/java/com/musinsa/processor/service/ScoringService.java \
        processor/src/main/resources/application.yml \
        processor/src/test/java/com/musinsa/processor/service/ScoringServiceTest.java \
        CLAUDE.md
git commit -m "feat(processor): 결손 지표를 중립값 50으로 채워 소표본 브랜드 점수 수축

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 2: DB — `brands.is_excluded` 컬럼

**Files:**
- Modify: `db/init.sql:2-12` (brands 테이블)
- Create: `db/migrations/20261218_add_brand_is_excluded.sql`
- Modify: `crawler/db/models.py` (`Brand` 클래스)

**Interfaces:**
- Produces: `brands.is_excluded BOOLEAN NOT NULL DEFAULT FALSE`, SQLAlchemy `Brand.is_excluded: Mapped[bool]`.

- [ ] **Step 1: `db/init.sql`의 brands 테이블에 컬럼을 추가한다**

`is_tracked        BOOLEAN NOT NULL DEFAULT FALSE,` 다음 줄에:

```sql
    is_excluded       BOOLEAN NOT NULL DEFAULT FALSE,   -- 리더보드 표시 제외 (crawler/config/excluded_brands.yaml 동기화)
```

- [ ] **Step 2: 마이그레이션 파일을 만든다**

`db/migrations/20261218_add_brand_is_excluded.sql`:

```sql
-- brands에 is_excluded 컬럼 추가 — 운영자가 리더보드에서 숨길 브랜드 표시
-- 진실 원천은 crawler/config/excluded_brands.yaml (brand_list 실행마다 동기화)
-- DEFAULT FALSE 로 기존 행 백필 → NOT NULL 충족, 무중단 적용 가능
ALTER TABLE brands
    ADD COLUMN IF NOT EXISTS is_excluded BOOLEAN NOT NULL DEFAULT FALSE;
```

- [ ] **Step 3: `crawler/db/models.py`의 `Brand`에 필드를 추가한다**

`is_tracked` 줄 다음에:

```python
    is_excluded: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
```

- [ ] **Step 4: 모델이 import되는지 확인한다**

Run: `cd crawler && ../.venv/bin/python -c "from db.models import Brand; print(Brand.is_excluded)"`
Expected: `Brand.is_excluded`

- [ ] **Step 5: (사용자 확인 후) Neon에 마이그레이션을 적용한다**

먼저 사용자에게 "운영 DB(Neon)의 brands 테이블에 is_excluded 컬럼을 추가해도 될까요?"라고 묻고 승인받는다. psql이 없고 Docker가 꺼져 있을 수 있으므로 psycopg2로 실행한다.

```bash
cd /Users/ko/Desktop/me/personal/musinsa-pipeline
set -a; . ./.env.neon.local; set +a
.venv/bin/python -I -c "
import os, psycopg2
c = psycopg2.connect(host=os.environ['DB_HOST'], port=os.environ['DB_PORT'], dbname=os.environ['DB_NAME'],
                     user=os.environ['DB_USER'], password=os.environ['DB_PASSWORD'], sslmode='require')
with c, c.cursor() as cur:
    cur.execute(open('db/migrations/20261218_add_brand_is_excluded.sql').read())
    cur.execute(\"SELECT column_name, data_type, column_default FROM information_schema.columns WHERE table_name='brands' AND column_name='is_excluded'\")
    print(cur.fetchall())
    cur.execute('SELECT COUNT(*) FILTER (WHERE is_excluded) FROM brands')
    print('excluded rows:', cur.fetchone()[0])
"
```

Expected: `[('is_excluded', 'boolean', 'false')]`, `excluded rows: 0`

grafana_ro는 `GRANT SELECT ON ALL TABLES` 권한이라 새 컬럼도 읽을 수 있다(테이블 단위 권한).

- [ ] **Step 6: 커밋**

```bash
git add db/init.sql db/migrations/20261218_add_brand_is_excluded.sql crawler/db/models.py
git commit -m "feat(db): brands.is_excluded 컬럼 추가 (리더보드 표시 제외)

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 3: crawler — `excluded_brands.yaml` 동기화

**Files:**
- Create: `crawler/config/excluded_brands.yaml`
- Modify: `crawler/collectors/brand_list_collector.py`
- Create: `tests/unit/test_brand_list_flags.py`
- Modify: `CLAUDE.md` (DB 쓰기 경계 표의 brands 행, "추적 브랜드 추가/해제" 절)
- Modify: `crawler/CLAUDE.md` (디렉토리 구조의 config 줄)

**Interfaces:**
- Consumes: Task 2의 `Brand.is_excluded`.
- Produces (`brand_list_collector.py`):
  - `_load_ids(path: Path, key: str) -> set[str]` — yaml의 `key` 아래 목록. 파일이 없으면 예외.
  - `_effective_excluded(tracked_ids: set[str], excluded_ids: set[str]) -> set[str]` — `excluded_ids - tracked_ids`. 겹치면 warning 로그.
  - `_sync_flag(column, ids: set[str]) -> int` — `_sync_tracked`를 일반화. 반환값은 바뀐 행 수.
  - `EXCLUDED_BRANDS_PATH: Path`

- [ ] **Step 1: pytest를 설치한다 (로컬 venv, 1회)**

Run: `.venv/bin/pip install pytest`
Expected: `Successfully installed ... pytest-...`

- [ ] **Step 2: 실패하는 단위 테스트를 쓴다**

`tests/unit/test_brand_list_flags.py`:

```python
"""brand_list_collector 의 yaml 목록 처리 단위 테스트 (DB·네트워크 불필요).

    .venv/bin/python -m pytest tests/unit/test_brand_list_flags.py -v
"""

from __future__ import annotations

import logging
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "crawler"))

from collectors.brand_list_collector import (  # noqa: E402
    EXCLUDED_BRANDS_PATH,
    TRACKED_BRANDS_PATH,
    _effective_excluded,
    _load_ids,
)


def test_load_ids_reads_key_and_strips(tmp_path):
    f = tmp_path / "x.yaml"
    f.write_text("excluded_brands:\n  - texx\n  - ' manul '\n  - ''\n", encoding="utf-8")
    assert _load_ids(f, "excluded_brands") == {"texx", "manul"}


def test_load_ids_empty_list_is_empty_set(tmp_path):
    f = tmp_path / "x.yaml"
    f.write_text("excluded_brands:\n", encoding="utf-8")
    assert _load_ids(f, "excluded_brands") == set()


def test_load_ids_missing_file_raises(tmp_path):
    with pytest.raises(FileNotFoundError):
        _load_ids(tmp_path / "nope.yaml", "excluded_brands")


def test_effective_excluded_tracked_wins_and_warns(caplog):
    with caplog.at_level(logging.WARNING):
        result = _effective_excluded({"aakam", "cord"}, {"aakam", "texx"})
    assert result == {"texx"}
    assert "aakam" in caplog.text


def test_effective_excluded_no_overlap_no_warning(caplog):
    with caplog.at_level(logging.WARNING):
        result = _effective_excluded({"aakam"}, {"texx"})
    assert result == {"texx"}
    assert caplog.text == ""


def test_real_config_files_parse():
    tracked = _load_ids(TRACKED_BRANDS_PATH, "tracked_brands")
    excluded = _load_ids(EXCLUDED_BRANDS_PATH, "excluded_brands")
    assert "aakam" in tracked
    assert excluded == {"texx", "doogiessupplyco", "unionbrotherhoods", "manul"}
```

- [ ] **Step 3: 실패를 확인한다**

Run: `.venv/bin/python -m pytest tests/unit/test_brand_list_flags.py -v`
Expected: FAIL — `ImportError: cannot import name 'EXCLUDED_BRANDS_PATH'`

- [ ] **Step 4: `excluded_brands.yaml`을 만든다**

`crawler/config/excluded_brands.yaml`:

```yaml
# 리더보드 제외 브랜드 목록 (musinsa_brand_id 기준) — DB brands.is_excluded 의 유일한 진실 원천.
# - Grafana 신흥/핫 리더보드에서만 숨긴다. 수집·스코어링은 그대로 (백분위 모집단 보존).
# - brand_id 는 브랜드 페이지 주소의 마지막 부분: https://www.musinsa.com/brand/texx → texx
# - tracked_brands.yaml 과 겹치면 추적이 우선한다 (경고 로그).
# - 반영 시점: 매일 brand_list 실행 (즉시 반영은 Actions → crawler → Run workflow → brand_list)
# - 목록에서 지우면 다음 실행 때 다시 보인다.

excluded_brands:
    - texx
    - doogiessupplyco
    - unionbrotherhoods
    - manul
```

- [ ] **Step 5: `brand_list_collector.py`를 수정한다**

(a) `TRACKED_BRANDS_PATH = ...` 아래에 추가:

```python
EXCLUDED_BRANDS_PATH = Path(__file__).resolve().parent.parent / "config" / "excluded_brands.yaml"
```

(b) `_load_tracked_ids()` 함수 전체를 다음 두 함수로 교체:

```python
def _load_ids(path: Path, key: str) -> set[str]:
    """yaml 이 없으면 예외 — 조용히 넘어가면 전체 브랜드의 플래그가 해제되므로."""
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    return {str(b).strip() for b in data.get(key) or [] if str(b).strip()}


def _effective_excluded(tracked_ids: set[str], excluded_ids: set[str]) -> set[str]:
    """추적 목록과 겹치는 제외 ID 는 추적 우선으로 제외에서 뺀다."""
    overlap = tracked_ids & excluded_ids
    if overlap:
        logger.warning("brand_list: 추적·제외 목록에 모두 있음 → 추적 우선: %s", sorted(overlap))
    return excluded_ids - tracked_ids
```

(c) `_sync_tracked()` 함수 전체를 다음으로 교체:

```python
def _sync_flag(column, ids: set[str]) -> int:
    """Brand 의 boolean 플래그(is_tracked / is_excluded)를 yaml 목록과 일치시킨다. 반환값은 값이 바뀐 행 수."""
    want = Brand.musinsa_brand_id.in_(ids)
    stmt = update(Brand).where(column.is_distinct_from(want)).values({column.key: want})
    with get_session() as session:
        return session.execute(stmt).rowcount
```

(d) `collect_brand_list()` 첫 줄 `tracked_ids = _load_tracked_ids()`를 다음으로 교체:

```python
    tracked_ids = _load_ids(TRACKED_BRANDS_PATH, "tracked_brands")
    excluded_ids = _effective_excluded(tracked_ids, _load_ids(EXCLUDED_BRANDS_PATH, "excluded_brands"))
```

(e) `collect_brand_list()` 끝부분

```python
    upserted = _upsert_brands(rows)
    changed = _sync_tracked(tracked_ids)
    logger.info("brand_list: upserted=%d tracked=%d tracked_changed=%d", upserted, len(tracked_ids), changed)
    return upserted
```

를 다음으로 교체:

```python
    upserted = _upsert_brands(rows)
    changed = _sync_flag(Brand.is_tracked, tracked_ids)
    excluded_changed = _sync_flag(Brand.is_excluded, excluded_ids)
    logger.info(
        "brand_list: upserted=%d tracked=%d tracked_changed=%d excluded=%d excluded_changed=%d",
        upserted, len(tracked_ids), changed, len(excluded_ids), excluded_changed,
    )
    return upserted
```

(f) 모듈 docstring의 `is_tracked` 줄 아래에 추가:

```
- `is_excluded` 는 excluded_brands.yaml 이 유일한 진실 원천 — 같은 방식으로 매 실행마다 맞춘다 (추적과 겹치면 추적 우선)
```

- [ ] **Step 6: 단위 테스트 통과를 확인한다**

Run: `.venv/bin/python -m pytest tests/unit/test_brand_list_flags.py -v`
Expected: 6 passed

- [ ] **Step 7: `_sync_flag`가 만드는 SQL을 DB 없이 확인한다**

Run:
```bash
cd crawler && ../.venv/bin/python -c "
from sqlalchemy import update
from sqlalchemy.dialects import postgresql
from db.models import Brand
col = Brand.is_excluded
want = Brand.musinsa_brand_id.in_({'texx'})
print(update(Brand).where(col.is_distinct_from(want)).values({col.key: want}).compile(dialect=postgresql.dialect(), compile_kwargs={'literal_binds': True}))
"
```
Expected: `UPDATE brands SET is_excluded=...` 형태로, `SET is_excluded=`와 `WHERE brands.is_excluded IS DISTINCT FROM`, `musinsa_brand_id IN ('texx')`가 모두 들어 있다. 괄호·공백은 SQLAlchemy 버전에 따라 조금 다를 수 있다.

- [ ] **Step 8: 문서를 고친다**

`CLAUDE.md`의 DB 쓰기 경계 표에서 brands 행 끝(`... (track.html 토글은 다음 실행 때 덮어써짐)`) 뒤에 이어서 추가:

```
. `is_excluded`도 같은 방식으로 `crawler/config/excluded_brands.yaml`과 일치 (리더보드 표시 제외 전용, 추적과 겹치면 추적 우선)
```

`### 추적 브랜드 추가/해제` 절 아래에 새 절 추가:

```markdown
### 리더보드 제외 추가/해제
`crawler/config/excluded_brands.yaml`에 brand_id 추가·삭제 후 커밋 → 다음 brand_list에 반영. Grafana 신흥/핫 리더보드에서만 숨김 (수집·스코어링은 그대로 — 다른 브랜드 백분위 보존).
```

`crawler/CLAUDE.md` 디렉토리 구조의 `├── config/          # tracked_brands.yaml (수동 지정 브랜드)`를 다음으로 바꾼다.

```
├── config/          # tracked_brands.yaml (수동 지정 브랜드), excluded_brands.yaml (리더보드 제외)
```

- [ ] **Step 9: 커밋**

```bash
git add crawler/config/excluded_brands.yaml crawler/collectors/brand_list_collector.py \
        tests/unit/test_brand_list_flags.py CLAUDE.md crawler/CLAUDE.md
git commit -m "feat(crawler): excluded_brands.yaml을 is_excluded의 진실 원천으로 동기화

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 4: Grafana — 신흥/핫 리더보드 분리

**Files:**
- Modify: `grafana/dashboards/musinsa-trends.json`
- Create (임시, 커밋 안 함): 스크래치패드 `edit_dashboard.py`, `check_panels.py`

**Interfaces:**
- Consumes: Task 2의 `brands.is_excluded`(Neon에 적용된 상태여야 Step 4 검증 가능).
- Produces: 대시보드 변수 `min_fans`, `hot_fans`; 패널 id 1 "신흥 상승 브랜드", 패널 id 14 "핫 상승 브랜드".

파일의 포맷(한 줄 객체 등)을 지키려고 JSON을 다시 직렬화하지 않고 텍스트로 편집한다.

- [ ] **Step 1: 편집 스크립트를 쓴다**

스크래치패드 경로 `/private/tmp/claude-501/s/968677540351/scratchpad/edit_dashboard.py`(세션이 바뀌었으면 현재 스크래치패드 경로를 쓴다):

```python
"""musinsa-trends.json 텍스트 편집: 리더보드를 신흥/핫 두 패널로 분리. 1회용."""
import json
import re
import sys
from pathlib import Path

path = Path(sys.argv[1])
s = path.read_text(encoding="utf-8")

# 1) 리더보드 아래 패널을 8칸 내린다 (새 핫 패널 자리). "y": N } 은 gridPos 에만 있다.
s = re.sub(r'"y": (\d+) \}', lambda m: f'"y": {int(m.group(1)) + 8} }}' if int(m.group(1)) >= 8 else m.group(0), s)

# 2) 패널 1 블록 추출
start = s.index('  "panels": [\n') + len('  "panels": [\n')
end_marker = '      "type": "table"\n    },\n'
end = s.index(end_marker, start) + len(end_marker)
p1 = s[start:end]

COLS = """SELECT
  b.name AS "브랜드",
  b.link_url AS "링크",
  ROUND(bs.total_score, 1) AS "종합",
  (bs.rank_change_score > 0)::int + (bs.fan_growth_score > 0)::int + (bs.soldout_speed_score > 0)::int
    + (bs.snap_buzz_score > 0)::int + (bs.review_velocity_score > 0)::int AS "근거",
  lf.fan_count AS "팬수",
  ROUND(bs.rank_change_score, 1) AS "랭킹",
  ROUND(bs.fan_growth_score, 1) AS "팬",
  ROUND(bs.soldout_speed_score, 1) AS "품절",
  ROUND(bs.snap_buzz_score, 1) AS "스냅",
  ROUND(bs.review_velocity_score, 1) AS "리뷰속도",
  bs.scored_at AT TIME ZONE 'Asia/Seoul' AS "기준시각"
FROM brand_scores bs
JOIN brands b ON b.id = bs.brand_id
JOIN LATERAL (
  SELECT f.fan_count FROM brand_fans f WHERE f.brand_id = b.id ORDER BY f.collected_at DESC LIMIT 1
) lf ON TRUE
WHERE bs.scored_at = (SELECT MAX(scored_at) FROM brand_scores)
  AND NOT b.is_tracked
  AND NOT b.is_excluded
"""
SQL_RISING = COLS + "  AND lf.fan_count >= ${min_fans:raw}\n  AND lf.fan_count < ${hot_fans:raw}\nORDER BY bs.total_score DESC"
SQL_HOT = COLS + "  AND lf.fan_count >= ${hot_fans:raw}\nORDER BY bs.total_score DESC"

old_sql_line = re.search(r'          "rawSql": .*\n', p1).group(0)
OVERRIDES_EXTRA = """          {
            "matcher": { "id": "byName", "options": "근거" },
            "properties": [
              { "id": "custom.cellOptions", "value": { "type": "auto" } },
              { "id": "custom.width", "value": 60 }
            ]
          },
          {
            "matcher": { "id": "byName", "options": "팬수" },
            "properties": [
              { "id": "custom.cellOptions", "value": { "type": "auto" } },
              { "id": "custom.width", "value": 90 }
            ]
          },
"""
anchor = '          {\n            "matcher": { "id": "byName", "options": "기준시각" },\n'
assert p1.count(anchor) == 1 and p1.count(old_sql_line) == 1


def make(sql: str, title: str, desc: str, pid: int, y: int) -> str:
    b = p1.replace(anchor, OVERRIDES_EXTRA + anchor)
    b = b.replace(old_sql_line, '          "rawSql": ' + json.dumps(sql, ensure_ascii=False) + ",\n")
    b = b.replace('"title": "상승 브랜드 리더보드 (최신 배치)"', f'"title": "{title}"')
    b = b.replace('      "gridPos": { "h": 8, "w": 24, "x": 0, "y": 0 },\n      "id": 1,',
                  f'      "gridPos": {{ "h": 8, "w": 24, "x": 0, "y": {y} }},\n      "id": {pid},')
    b = b.replace('      "datasource": { "type": "postgres", "uid": "musinsa-postgres" },\n      "fieldConfig"',
                  '      "datasource": { "type": "postgres", "uid": "musinsa-postgres" },\n'
                  f'      "description": {json.dumps(desc, ensure_ascii=False)},\n      "fieldConfig"', 1)
    return b


rising = make(SQL_RISING, "신흥 상승 브랜드 (팬 $min_fans~$hot_fans, 최신 배치)",
              "최신 팬수가 min_fans 이상 hot_fans 미만. 추적·제외(excluded_brands.yaml) 브랜드는 숨김. 근거 = 점수가 있는 지표 수(최대 5).", 1, 0)
hot = make(SQL_HOT, "핫 상승 브랜드 (팬 $hot_fans 이상, 최신 배치)",
           "최신 팬수가 hot_fans 이상. 추적·제외(excluded_brands.yaml) 브랜드는 숨김. 근거 = 점수가 있는 지표 수(최대 5).", 14, 8)
s = s[:start] + rising + hot + s[end:]

# 3) 대시보드 변수 추가
VARS = """      {
        "current": { "selected": false, "text": "1000", "value": "1000" },
        "hide": 0,
        "label": "신흥 최소 팬수",
        "name": "min_fans",
        "options": [{ "selected": true, "text": "1000", "value": "1000" }],
        "query": "1000",
        "type": "textbox"
      },
      {
        "current": { "selected": false, "text": "30000", "value": "30000" },
        "hide": 0,
        "label": "핫 기준 팬수",
        "name": "hot_fans",
        "options": [{ "selected": true, "text": "30000", "value": "30000" }],
        "query": "30000",
        "type": "textbox"
      },
"""
t_anchor = '  "templating": {\n    "list": [\n'
assert s.count(t_anchor) == 1
s = s.replace(t_anchor, t_anchor + VARS)

json.loads(s)  # 유효한 JSON 인지 확인
path.write_text(s, encoding="utf-8")
print("ok")
```

- [ ] **Step 2: 스크립트를 실행하고 구조를 확인한다**

Run:
```bash
cd /Users/ko/Desktop/me/personal/musinsa-pipeline
python3 -I /private/tmp/claude-501/s/968677540351/scratchpad/edit_dashboard.py grafana/dashboards/musinsa-trends.json
python3 -c "
import json
d = json.load(open('grafana/dashboards/musinsa-trends.json'))
print([(p['id'], p['gridPos']['y'], p['title']) for p in d['panels']])
print([v['name'] for v in d['templating']['list']])
ids = [p['id'] for p in d['panels']]; assert len(ids) == len(set(ids))
"
```
Expected: `ok`. 첫 두 항목이 `(1, 0, '신흥 상승 브랜드 ...')`, `(14, 8, '핫 상승 브랜드 ...')`이고 다음이 `(2, 16, ...)`, 마지막이 `(13, 67, ...)`. 변수는 `['min_fans', 'hot_fans', 'brand']`.

- [ ] **Step 3: 패널 SQL 검증 스크립트를 쓴다**

`/private/tmp/claude-501/s/968677540351/scratchpad/check_panels.py`:

```python
"""대시보드 리더보드 SQL을 변수 치환 후 Neon(읽기 전용 계정)에서 실행해 상위 10개를 출력."""
import json
import os
import sys

import psycopg2

d = json.load(open(sys.argv[1], encoding="utf-8"))
vals = {"${min_fans:raw}": "1000", "${hot_fans:raw}": "30000"}
c = psycopg2.connect(host=os.environ["DB_HOST"], port=os.environ["DB_PORT"], dbname=os.environ["DB_NAME"],
                     user=os.environ["GRAFANA_DB_USER"], password=os.environ["GRAFANA_DB_PASSWORD"], sslmode="require")
c.set_session(readonly=True)
for p in d["panels"]:
    if p["id"] not in (1, 14):
        continue
    sql = p["targets"][0]["rawSql"]
    for k, v in vals.items():
        sql = sql.replace(k, v)
    cur = c.cursor()
    cur.execute(sql)
    rows = cur.fetchall()
    print(f"== {p['title']} — {len(rows)} rows")
    for r in rows[:10]:
        print(f"  {r[0]:<20} 종합={r[2]} 근거={r[3]} 팬수={r[4]}")
```

- [ ] **Step 4: Neon에서 두 패널 SQL을 실행해 확인한다**

Run:
```bash
set -a; . ./.env.neon.local; set +a
.venv/bin/python -I /private/tmp/claude-501/s/968677540351/scratchpad/check_panels.py grafana/dashboards/musinsa-trends.json
```
Expected: 두 패널 모두 에러 없이 행이 나온다. 신흥 패널의 팬수는 모두 1000 이상 30000 미만, 핫 패널은 모두 30000 이상이다. 추적 브랜드(예: 아캄)는 보이지 않는다. 이 시점의 점수는 아직 옛 방식이고 `is_excluded`도 모두 FALSE다. 그래서 텍스(팬 22,665)는 신흥 패널에 보일 수 있다. 최종 확인은 Task 5에서 한다.

- [ ] **Step 5: 커밋**

```bash
git add grafana/dashboards/musinsa-trends.json
git commit -m "feat(grafana): 리더보드를 신흥/핫 두 패널로 분리, 추적·제외 브랜드 숨김

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 5: 배포와 운영 확인

**Files:** 없음 (운영 작업)

각 단계 전에 사용자 확인을 받는다.

- [ ] **Step 1: (사용자 확인) main에 push한다**

작업 브랜치에서 했다면 main에 merge한다. 이후 `git push origin main`.
Expected: push 성공. 이후 예약 실행되는 crawler·processor부터 새 코드를 쓴다.

- [ ] **Step 2: (사용자 확인) brand_list를 수동 실행하고 제외 플래그를 확인한다**

```bash
gh workflow run crawler.yml -f job=brand_list
sleep 15; gh run list --workflow crawler.yml --limit 1   # 끝날 때까지 gh run watch <id>
```
Expected: run이 success로 끝나고, 로그에 `excluded=4 excluded_changed=N`이 찍힌다. N은 DB에 있는 브랜드 수로, 4 이하다. 확인 쿼리(읽기 전용):

```sql
SELECT musinsa_brand_id, is_excluded FROM brands WHERE is_excluded;
```
Expected: `texx`, `doogiessupplyco`, `unionbrotherhoods`, `manul` 중 DB에 있는 것들.

- [ ] **Step 3: (사용자 확인) processor를 수동 실행한다**

```bash
gh workflow run processor.yml
```
Expected: run이 success로 끝난다. 최신 배치에서 다음 쿼리의 결과가 0이다. 지표가 1개뿐인데 총점이 75를 넘는 브랜드를 찾는 쿼리로, 결손 지표 4개가 50으로 채워지면 최대 (100·0.35+50·0.9)/1.25 = 64 정도여야 한다.

```sql
WITH s AS (SELECT * FROM brand_scores WHERE scored_at = (SELECT MAX(scored_at) FROM brand_scores))
SELECT COUNT(*) FROM s
WHERE ((rank_change_score>0)::int+(fan_growth_score>0)::int+(soldout_speed_score>0)::int
      +(snap_buzz_score>0)::int+(review_velocity_score>0)::int) = 1
  AND total_score > 75;
```

- [ ] **Step 4: 패널 SQL을 다시 실행해 최종 결과를 확인한다**

Task 4 Step 4 명령을 다시 실행한다.
Expected: 두 패널 어디에도 텍스·두기스·유니온브라더후드·마눌·CD 프로젝트 레드 같은 지표 1개짜리 고득점 브랜드가 상위에 없다. 결과를 사용자에게 보여준다.

- [ ] **Step 5: (사용자) Grafana Cloud에 대시보드를 반영한다**

Grafana Cloud(`https://mintclover2647.grafana.net`)에는 provisioning이 없다. 사용자에게 두 방법을 안내한다.
- (a) UI: Dashboards → New → Import → `grafana/dashboards/musinsa-trends.json` 업로드 → 같은 uid(`musinsa-trends`) 덮어쓰기
- (b) API: 사용자가 서비스 계정 토큰을 발급해 주면 `POST /api/dashboards/db`(`{"dashboard": ..., "overwrite": true}`)로 반영하고, 작업 후 토큰 삭제를 안내한다.

Expected: Cloud 대시보드 맨 위에 "신흥 상승 브랜드"와 "핫 상승 브랜드" 두 패널, 상단에 `min_fans` / `hot_fans` 입력칸이 보인다.

- [ ] **Step 6: 다음 작업으로 넘어간다**

설계 문서의 "범위 밖" 두 가지를 이어서 다룬다: 순위 수집 버그, Actions 예약 지연·누락.
