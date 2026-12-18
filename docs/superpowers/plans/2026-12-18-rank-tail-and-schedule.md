# 순위 꼬리 제외 + rankings 수집 빈도 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 무신사 랭킹 리스트 끝의 순서 없는 구간을 순위 변화 계산에서 빼고, GitHub Actions 누락을 감안해 rankings 수집 빈도를 늘린다.

**Architecture:** `BrandRankingRepository.aggregateRankChange`의 native SQL에서 수집 1회분(`collected_at`)마다 하위 `rank-tail-trim`(15%)을 제외하고 일별 중앙값을 낸다. 원본 테이블은 건드리지 않는다. crawler 워크플로의 rankings cron을 3시간 간격으로 바꾼다.

**Tech Stack:** Java 21 / Spring Boot / Spring Data JPA native query (PostgreSQL), GitHub Actions YAML

**Spec:** `docs/superpowers/specs/2026-12-18-rank-tail-and-schedule-design.md`

## Global Constraints

- 제외 비율: `scoring.thresholds.rank-tail-trim: 0.15` (`application.yml`). 하드코딩 금지 — `ScoringConfig.Thresholds`로 주입.
- 조건식: 같은 `collected_at`의 행 수를 n이라 할 때 `rank <= n * (1 - :rankTailTrim)`인 행만 사용.
- `brand_rankings` 원본 데이터는 수정·삭제하지 않는다.
- Native Query 컨벤션: 컬럼 alias는 따옴표로 camelCase 보존(`AS "brandId"`).
- rankings cron: `12 */3 * * *`. `Resolve job` case 문의 문자열도 똑같이 바꾼다.
- 운영 DB 접속정보를 넣은 채로 `./gradlew build/test`를 돌리지 않는다 → `env -u DB_USER -u DB_PASSWORD ./gradlew ...`.
- 루트 `CLAUDE.md`는 gitignore 대상이다. 문서는 디스크에서만 고치고 커밋하지 않는다.
- 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. push 금지(컨트롤러가 배포).

---

### Task 1: processor — 순위 꼬리 제외

**Files:**
- Modify: `processor/src/main/java/com/musinsa/processor/config/ScoringConfig.java` (`Thresholds`)
- Modify: `processor/src/main/java/com/musinsa/processor/repository/BrandRankingRepository.java`
- Modify: `processor/src/main/java/com/musinsa/processor/service/ScoringService.java:72`
- Modify: `processor/src/main/resources/application.yml`
- Modify: `processor/src/test/java/com/musinsa/processor/service/ScoringServiceTest.java:23`
- Modify (디스크만): `CLAUDE.md`
- Create (임시, 커밋 안 함): `/private/tmp/claude-501/s/968677540351/scratchpad/rank_trim_check.py`

**Interfaces:**
- Produces: `ScoringConfig.Thresholds`의 마지막 컴포넌트 `double rankTailTrim`. `BrandRankingRepository.aggregateRankChange(int minRankDays, double decayLambda, double rankTailTrim)`.

- [ ] **Step 1: 바꾸기 전 SQL 결과를 기록할 검증 스크립트를 만든다**

`/private/tmp/claude-501/s/968677540351/scratchpad/rank_trim_check.py`:

```python
"""aggregateRankChange SQL의 trim 적용 전/후를 Neon(읽기 전용)에서 비교한다."""
import os
import re
import sys

import psycopg2

java = open(sys.argv[1], encoding="utf-8").read()
sql = re.search(r'@Query\(value = """(.*?)"""', java, re.S).group(1)
trim = float(sys.argv[2]) if len(sys.argv) > 2 else None
sql = sql.replace(":minRankDays", "3").replace(":decayLambda", "0.231")
if ":rankTailTrim" in sql:
    sql = sql.replace(":rankTailTrim", str(trim if trim is not None else 0.15))

c = psycopg2.connect(host=os.environ["DB_HOST"], port=os.environ["DB_PORT"], dbname=os.environ["DB_NAME"],
                     user=os.environ["GRAFANA_DB_USER"], password=os.environ["GRAFANA_DB_PASSWORD"], sslmode="require")
c.set_session(readonly=True)
cur = c.cursor()
cur.execute(f"SELECT b.musinsa_brand_id, q.\"rankSlope\", q.\"daysObserved\" FROM ({sql}) q JOIN brands b ON b.id = q.\"brandId\"")
rows = {r[0]: (r[1], r[2]) for r in cur.fetchall()}
print("brands with rankSlope:", len(rows))
for bid in ["aakam", "thisisneverthat", "texx", "era", "insanegarage", "peplee", "not4nerd", "kichul"]:
    v = rows.get(bid)
    print(f"  {bid:18} slope={None if v is None or v[0] is None else round(v[0], 4)} days={None if v is None else v[1]}")
slopes = sorted(abs(v[0]) for v in rows.values() if v[0] is not None)
print("p50 |slope|:", round(slopes[len(slopes) // 2], 4), " p95 |slope|:", round(slopes[int(len(slopes) * 0.95)], 4))
```

Run (바꾸기 전 기준값):
```bash
cd /Users/ko/Desktop/me/personal/musinsa-pipeline
set -a; . ./.env.neon.local; set +a
.venv/bin/python -I /private/tmp/claude-501/s/968677540351/scratchpad/rank_trim_check.py \
  processor/src/main/java/com/musinsa/processor/repository/BrandRankingRepository.java | tee /private/tmp/claude-501/s/968677540351/scratchpad/rank_before.txt
```
Expected: `brands with rankSlope:` 숫자, 브랜드 8개의 slope/days, p50·p95 출력. 이 출력을 보고서에 붙인다.

- [ ] **Step 2: 테스트의 `Thresholds` 생성자를 먼저 바꿔 컴파일 실패를 확인한다**

`ScoringServiceTest.java:23`:

```java
                new ScoringConfig.Thresholds(500, 3, 4, 24, 5.0, 3, 24, 5.0, 0.15),
```

Run: `cd processor && env -u DB_USER -u DB_PASSWORD ./gradlew test --tests "com.musinsa.processor.service.ScoringServiceTest"`
Expected: FAIL — `constructor Thresholds in record Thresholds cannot be applied to given types`

- [ ] **Step 3: `Thresholds`에 필드를 추가한다**

```java
    public record Thresholds(
            int minFanCount,
            int minRankDays,
            int minFanDays,
            int soldoutHoldHours,
            double soldoutShrinkage,
            int minSnapDays,
            int reviewHoldHours,
            double reviewShrinkage,
            double rankTailTrim) {
    }
```

- [ ] **Step 4: `application.yml`에 설정을 추가한다**

`thresholds:` 아래 `min-rank-days: 3` 줄 다음에:

```yaml
    rank-tail-trim: 0.15      # rank_change: 수집 1회분마다 리스트 하위 15% 제외 — 무신사 API가 끝에 순서 없는 브랜드를 붙임 (2026-12-18 분석)
```

- [ ] **Step 5: repository SQL과 시그니처를 바꾼다**

`BrandRankingRepository.java`의 `daily` CTE를 다음으로 교체하고 앞에 `snap` CTE를 추가한다(`weighted` 이하는 그대로).

```java
    @Query(value = """
            WITH snap AS (
                SELECT
                    brand_id,
                    collected_at,
                    rank,
                    COUNT(*) OVER (PARTITION BY collected_at)              AS n
                FROM brand_rankings
                WHERE collected_at >= NOW() - INTERVAL '7 days'
            ),
            daily AS (
                SELECT
                    brand_id,
                    date_trunc('day', collected_at)                        AS d,
                    percentile_cont(0.5) WITHIN GROUP (ORDER BY rank)      AS med_rank
                FROM snap
                WHERE rank <= n * (1 - :rankTailTrim)
                GROUP BY brand_id, date_trunc('day', collected_at)
            ),
```

메서드 시그니처:

```java
    List<RankRawDto> aggregateRankChange(
            @Param("minRankDays") int minRankDays,
            @Param("decayLambda") double decayLambda,
            @Param("rankTailTrim") double rankTailTrim);
```

Javadoc의 `- 하루 med_rank(중앙값)로 일시적 튐 차단` 줄 위에 추가:

```java
     * - 수집 1회분(collected_at)마다 리스트 하위 rankTailTrim 비율 제외: 무신사 API 는 리스트 끝에
     *   점수 없는 브랜드를 임의 순서로 붙인다 (평소 1위 브랜드가 609위로 찍힘). 원본은 보존.
```

- [ ] **Step 6: `ScoringService.run()`의 호출부를 바꾼다**

```java
        rankingRepository.aggregateRankChange(t.minRankDays(), lambda, t.rankTailTrim()).forEach(r -> {
```

- [ ] **Step 7: 빌드와 단위 테스트를 확인한다**

Run: `cd processor && env -u DB_USER -u DB_PASSWORD ./gradlew build`
Expected: BUILD SUCCESSFUL, ScoringServiceTest 9개 통과.

- [ ] **Step 8: 바꾼 SQL을 Neon에서 실행해 전/후를 비교한다**

Run:
```bash
cd /Users/ko/Desktop/me/personal/musinsa-pipeline
set -a; . ./.env.neon.local; set +a
.venv/bin/python -I /private/tmp/claude-501/s/968677540351/scratchpad/rank_trim_check.py \
  processor/src/main/java/com/musinsa/processor/repository/BrandRankingRepository.java 0.15 | tee /private/tmp/claude-501/s/968677540351/scratchpad/rank_after.txt
diff /private/tmp/claude-501/s/968677540351/scratchpad/rank_before.txt /private/tmp/claude-501/s/968677540351/scratchpad/rank_after.txt
```
Expected: SQL 에러가 없다. 브랜드 수가 조금 줄어든다(수십 개 이내). 아캄처럼 꼬리로 튀던 상위 브랜드의 |slope|가 줄고, p95 |slope|도 줄거나 비슷하다. 전/후 출력을 둘 다 보고서에 붙인다. 브랜드 수가 절반 이하로 줄거나 SQL 에러가 나면 멈추고 BLOCKED로 보고한다.

- [ ] **Step 9: `CLAUDE.md`(디스크만)의 지표 표를 고친다**

`| rank_change | 0.35 | 7일 감쇠가중 WLS, \`y = -ln(med_rank)\` |`를 다음으로 바꾼다.

```markdown
| rank_change | 0.35 | 7일 감쇠가중 WLS, `y = -ln(med_rank)`. 수집 1회분마다 하위 15% 제외 (API가 리스트 끝에 순서 없는 브랜드를 붙임) |
```

- [ ] **Step 10: 커밋**

```bash
git add processor/src/main/java/com/musinsa/processor/config/ScoringConfig.java \
        processor/src/main/java/com/musinsa/processor/repository/BrandRankingRepository.java \
        processor/src/main/java/com/musinsa/processor/service/ScoringService.java \
        processor/src/main/resources/application.yml \
        processor/src/test/java/com/musinsa/processor/service/ScoringServiceTest.java
git commit -m "fix(processor): 순위 변화 집계에서 랭킹 리스트 하위 15% 제외 (API 꼬리 이상치)

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 2: crawler 워크플로 — rankings 3시간 간격

**Files:**
- Modify: `.github/workflows/crawler.yml`
- Modify (디스크만): `CLAUDE.md` (수집 스케줄 줄)

- [ ] **Step 1: cron 줄을 바꾼다**

```yaml
    - cron: "12 17,23,5,11 * * *"   # rankings    02:12 / 08:12 / 14:12 / 20:12 KST
```
→
```yaml
    - cron: "12 */3 * * *"          # rankings    3시간 간격 (KST 00·03·06·09·12·15·18·21시 12분). Actions가 예약의 절반 이상을 누락해 빈도를 늘림
```

- [ ] **Step 2: case 문을 바꾼다**

```
            "12 17,23,5,11 * * *") job=rankings ;;
```
→
```
            "12 */3 * * *")        job=rankings ;;
```

- [ ] **Step 3: YAML 파싱과 매핑을 확인한다**

Run:
```bash
cd /Users/ko/Desktop/me/personal/musinsa-pipeline
.venv/bin/python -c "
import yaml
w = yaml.safe_load(open('.github/workflows/crawler.yml'))
crons = [s['cron'] for s in w[True]['schedule']]
print(crons)
script = next(s['run'] for s in w['jobs']['collect']['steps'] if s.get('id') == 'job')
for c in crons:
    assert f'\"{c}\")' in script, c
print('all crons mapped')
"
```
Expected: `['2 15 * * *', '12 15,21,3,9 * * *', '12 */3 * * *', '22 18 * * *', '12 4 * * *']`, `all crons mapped`. (PyYAML은 키 `on`을 `True`로 읽는다.)

- [ ] **Step 4: `CLAUDE.md`(디스크만) 수집 스케줄을 고친다**

`fans 00:02 / products 00:12·06:12·12:12·18:12 (1회 ~25분) / rankings 02:12·08:12·14:12·20:12 / brand_list 03:22 / snaps 13:12 / scoring 01:30`을 다음으로 바꾼다.

```markdown
fans 00:02 / products 00:12·06:12·12:12·18:12 (1회 ~35분) / rankings 3시간 간격(매시 12분, 하루 8회) / brand_list 03:22 / snaps 13:12 / scoring 01:30
※ 무료 Actions 예약은 best-effort — 2026-12 실측: 하루 여러 번인 작업은 45%만 실행, 하루 1회 작업은 수 시간~20시간 지연. 정시성이 필요하면 외부 스케줄러로 workflow_dispatch 호출 (미적용)
```

- [ ] **Step 5: 커밋**

```bash
git add .github/workflows/crawler.yml
git commit -m "ci(crawler): rankings 예약을 3시간 간격으로 늘려 Actions 누락 보완

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 3: 배포 (컨트롤러)

리더보드 계획의 배포와 함께 진행한다.
- main push → processor 수동 실행 → 최신 배치 확인.
- 새 cron(`12 */3 * * *`)으로 rankings 실행이 생기는지 `gh run list`로 확인한다. 예약 실행이므로 몇 시간 뒤에 확인할 수 있다.
