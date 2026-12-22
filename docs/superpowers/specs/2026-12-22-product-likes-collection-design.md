# 상품 좋아요 수집 + 스냅 광고 구분

날짜: 2026-12-22 · 상태: 설계 확정, 스펙 검토 대기

## 배경

- 품절·리뷰 지표는 표본이 부족하다. 최근 14일에 실제 품절이 확인된 브랜드는 6개, 리뷰가 늘어난 상품은 8개다.
- 상품 좋아요는 표본이 훨씬 많다. 최근 상품 200개 중 좋아요 0개는 3%, 같은 상품의 리뷰 0개는 77%였다. 공개 API가 한 번에 200개를 받는다.
- 스냅은 총점에서 뺐다. 12/22 STREET 상위 100개 중 광고 표시가 없는 유저 스냅은 37개뿐이었다. 지금 DB에는 이를 구분할 정보가 없다.

둘 다 과거 값을 구할 수 없으므로 수집을 먼저 시작하고, 점수에 넣을지는 검증한 뒤 정한다.

## 목표

- 신상품의 좋아요 수를 날짜별로 쌓아, 과거 시점의 점수를 다시 계산할 수 있게 한다.
- 스냅 언급 중 광고가 아닌 유저 언급을 따로 센다.
- 점수 계산과 대시보드는 바꾸지 않는다.

## 설계

### 1. 스키마

```sql
CREATE TABLE product_likes (
    product_id    VARCHAR(100) NOT NULL,
    like_count    INTEGER      NOT NULL,
    collected_at  TIMESTAMP    NOT NULL,   -- 한 번의 실행은 모두 같은 값
    PRIMARY KEY (collected_at, product_id)
);

ALTER TABLE brand_snap_mentions
    ADD COLUMN organic_mention_count INTEGER;   -- NULL = 이 열이 생기기 전의 행
```

- `db/init.sql`을 고치고 `db/migrations/20261222_add_product_likes_and_organic_snaps.sql`을 따로 쓴다(`IF NOT EXISTS` 사용).
- 기본 키는 수집 시각이 앞이다. "오늘 수집했는가"와 기간 조회가 추가 인덱스 없이 된다.
- 브랜드는 `new_products`와 조인해 찾는다. 상품이 여러 카테고리에 있을 수 있으므로 조인할 때 `DISTINCT`가 필요하다.
- `grafana_ro`의 읽기 권한은 기존 `ALTER DEFAULT PRIVILEGES`로 자동 부여된다. 마이그레이션 후 확인한다.
- processor 엔티티는 바꾸지 않는다. `ddl-auto: validate`는 DB에만 있는 테이블과 열을 문제 삼지 않는다.

### 2. 좋아요 수집기 (`crawler/collectors/product_like_collector.py`)

- 대상: `new_products`에서 `first_seen_at`이 최근 28일 안이고, 그 브랜드의 첫 수집 시각보다 늦은 상품(중복 제거). 12/22 기준 약 1,430개.
- 호출: `POST https://like.musinsa.com/like/api/v2/liketypes/goods/counts`, body `{"gf":"A","relationIds":[...]}`, 200개씩, 요청 사이 `polite_sleep()`. 응답 구조는 팬수 API와 같다.
- 하루 1회: 오늘 행이 있으면 바로 끝낸다(`fan_collector`와 같은 방식).
- 실패 처리
  - 일부 요청 실패: 로그를 남기고 받은 만큼 저장한다. 그날은 다시 수집하지 않는다.
  - 대상이 있는데 한 개도 못 받음: 예외를 던져 작업을 실패로 끝낸다(exit 1).
  - 대상이 없음: 경고 로그를 남기고 0을 반환한다.
  - 응답에 없는 상품(삭제 등): 저장하지 않는다.

### 3. 실행

- `main.py`의 `ONE_SHOT_JOBS`와 로컬 APScheduler에 `product_likes`를 추가한다.
- `crawler.yml`: cron `22 15 * * *`(00:22 KST), `Resolve job`의 case문, 수동 실행 선택지까지 세 곳을 함께 고친다.
- Actions 예약은 몇 시간씩 밀릴 수 있다. 분석할 때는 날짜 수가 아니라 `collected_at` 차이로 하루 증가량을 구한다.

### 4. 스냅 (`snap_collector.py`)

- `organic_mention_count` = 아래 두 조건을 모두 만족하는 스냅 중 그 브랜드를 태그한 수. 없으면 0.
  - `contentType`이 `USER_SNAP`
  - 본문과 태그에 `광고`, `협찬`, `제공받`이 없음
- `mention_count` 등 기존 열의 의미와 값은 바꾸지 않는다.
- 한계: "광고 아님"이라고 쓴 스냅도 광고로 센다. 표시 없는 광고는 걸러내지 못한다.

### 5. 문서

- 루트 `CLAUDE.md`(쓰기 경계, 수집 스케줄)와 `crawler/CLAUDE.md`(API, 적재 전략)를 고친다. gitignore 대상이라 로컬에만 남는다.

## 용량

하루 약 1,430행, 1년 약 52만 행, 50~60MB로 추정한다. DB는 12/22 현재 44MB, 한도는 0.5GB다.

## 테스트

- 단위 테스트(DB·네트워크 없이)
  - 광고 판정: 유저 스냅 일반, `#광고` 태그, 본문의 `제공받`, `BRAND_SNAP`, `CODISHOP_SNAP`
  - 브랜드 집계: 광고 스냅은 `mention_count`에만, 일반 스냅은 두 값 모두에 더해짐
  - 좋아요 응답 파싱, 200개 단위 분할
  - 일부 요청 실패 시 나머지 반환, 전부 실패 시 예외
- 일회용 PostgreSQL에서
  - 기존 스키마에 마이그레이션을 두 번 적용해도 오류가 없는지
  - 대상 선택: 첫 수집분·28일 이전 상품 제외, 카테고리 중복 1회
  - 같은 날 두 번째 실행은 저장하지 않음

## 배포와 확인

1. 운영 DB(Neon)에 마이그레이션 적용 — **실행 직전에 사용자 확인**
2. main push — 순서가 바뀌면 스냅 수집이 없는 열 때문에 실패한다
3. `product_likes`를 수동 실행해 행 수를 확인하고, 다음 스냅 수집에서 새 열이 채워지는지 확인한다

## 이후 판단

- 1월 말: 좋아요 증가 속도를 2026-12-22 점수 검증과 같은 방식으로 평가한다(신호 2주, 이후 결과 2주). 맞히면 별도 스펙으로 점수에 추가하고, 아니면 수집을 중단할지 정한다.
- 스냅은 표본이 적어 점수 재도입을 전제로 하지 않는다. 먼저 발굴 표에서 광고 브랜드를 구분하는 데 쓴다.
