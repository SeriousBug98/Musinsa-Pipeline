# 상품 좋아요 수집 + 스냅 광고 구분 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 신상품 좋아요 수를 날짜별로 쌓고, 스냅 언급 중 광고가 아닌 유저 언급을 따로 센다.

**Architecture:** 새 수집기 `product_like_collector.py`가 팬수 수집기의 API 호출 함수를 재사용해 `product_likes`에 하루 1회 적재한다. `snap_collector.py`는 집계 부분을 함수로 떼어 내고 `organic_mention_count`를 더한다. 점수 계산과 대시보드는 바꾸지 않는다.

**Tech Stack:** Python 3.11+ / requests / SQLAlchemy 2 / PostgreSQL, pytest, GitHub Actions

**Spec:** `docs/superpowers/specs/2026-12-22-product-likes-collection-design.md`

## Global Constraints

- 대상 상품: `first_seen_at`이 최근 28일 안이고 그 브랜드의 첫 수집 시각보다 늦은 상품. 요청당 200개, 요청 사이 `polite_sleep()`.
- 광고 표시: 본문·태그의 `광고`, `협찬`, `제공받`. 유저 스냅은 `contentType == "USER_SNAP"`.
- 기존 열의 의미와 값은 바꾸지 않는다.
- cron `22 15 * * *`(00:22 KST) — `schedule`, `Resolve job` case문, `workflow_dispatch` 선택지를 함께 고친다.
- 테스트와 확인에 운영 DB 접속정보를 쓰지 않는다. 운영 DB 변경과 push는 사용자 확인 후에 한다.
- `CLAUDE.md`, `crawler/CLAUDE.md`는 gitignore 대상이다. 디스크에서만 고친다.
- 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.

---

### Task 1: 스키마와 좋아요 수집기

**Files:**
- Create: `db/migrations/20261222_add_product_likes_and_organic_snaps.sql`, `crawler/collectors/product_like_collector.py`, `tests/unit/test_product_likes.py`
- Modify: `db/init.sql`, `crawler/db/models.py`, `crawler/collectors/fan_collector.py`(`_fetch_counts`에 url 인자), `crawler/main.py`, `.github/workflows/crawler.yml`

**Interfaces:**
- Produces: `collect_product_likes() -> int`, `_fetch_all(http, product_ids: list[str]) -> dict[str, int]`, `_select_target_products(session, now: datetime) -> list[str]`, 모델 `ProductLike`, 열 `brand_snap_mentions.organic_mention_count`.

- [ ] **Step 1: 실패하는 테스트를 쓴다** — `tests/unit/test_product_likes.py`

```python
"""product_like_collector 단위 테스트 (DB·네트워크 불필요).

    .venv/bin/python -m pytest tests/unit/test_product_likes.py -v
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "crawler"))

from collectors import product_like_collector as plc  # noqa: E402


class FakeResponse:
    def __init__(self, items):
        self._items = items

    def raise_for_status(self):
        pass

    def json(self):
        return {"data": {"contents": {"items": self._items}}}


class FakeHttp:
    """요청마다 받은 id 를 기록하고, fail_calls 에 있는 순번의 요청은 실패시킨다."""

    def __init__(self, fail_calls=()):
        self.calls = []
        self.fail_calls = set(fail_calls)

    def post(self, url, json, timeout):
        self.calls.append((url, json))
        if len(self.calls) in self.fail_calls:
            raise RuntimeError("boom")
        return FakeResponse(
            [{"likeType": "GOODS", "relationId": i, "count": int(i) * 10} for i in json["relationIds"]]
        )


@pytest.fixture(autouse=True)
def no_sleep(monkeypatch):
    monkeypatch.setattr(plc, "polite_sleep", lambda: None)


def test_fetch_all_splits_into_batches_of_200():
    http = FakeHttp()
    ids = [str(i) for i in range(450)]

    likes = plc._fetch_all(http, ids)

    assert [len(body["relationIds"]) for _, body in http.calls] == [200, 200, 50]
    assert {url for url, _ in http.calls} == {plc.LIKE_URL}
    assert len(likes) == 450
    assert likes["7"] == 70


def test_fetch_all_keeps_other_batches_when_one_fails():
    likes = plc._fetch_all(FakeHttp(fail_calls=[2]), [str(i) for i in range(450)])

    assert len(likes) == 250
    assert "0" in likes and "200" not in likes and "449" in likes


def test_fetch_all_raises_when_nothing_received():
    with pytest.raises(RuntimeError, match="no like counts"):
        plc._fetch_all(FakeHttp(fail_calls=[1, 2, 3]), [str(i) for i in range(450)])
```

- [ ] **Step 2: 실패를 확인한다** — `.venv/bin/python -m pytest tests/unit/test_product_likes.py -q` → `ImportError: product_like_collector`

- [ ] **Step 3: 구현한다**

마이그레이션 `db/migrations/20261222_add_product_likes_and_organic_snaps.sql`:

```sql
-- 신상품 좋아요 수를 날짜별로 쌓는 테이블 (append-only, 하루 1회)
-- 브랜드는 new_products 와 조인해 찾는다 (상품이 여러 카테고리에 있을 수 있어 DISTINCT 필요)
CREATE TABLE IF NOT EXISTS product_likes (
    product_id    VARCHAR(100) NOT NULL,
    like_count    INTEGER NOT NULL,
    collected_at  TIMESTAMP NOT NULL,
    PRIMARY KEY (collected_at, product_id)
);

-- 광고·협찬 표시가 없는 유저 스냅만 센 언급 수. NULL = 이 열이 생기기 전의 행
ALTER TABLE brand_snap_mentions
    ADD COLUMN IF NOT EXISTS organic_mention_count INTEGER;
```

`db/init.sql`: `new_products` 인덱스 뒤에 같은 테이블을, `brand_snap_mentions`의 `period` 앞에 같은 열을 넣는다.

`crawler/collectors/product_like_collector.py`:

```python
"""신상품 좋아요 수 수집기.

최근 28일 안에 나온 신상품의 좋아요 수를 product_likes 에 날짜별로 쌓는다 (append-only).
브랜드의 첫 수집분은 신상품이 아니라 기존 상품 목록이므로 제외 — processor 의 품절·리뷰 지표와 같은 기준.

1일 1회 보장: 오늘 collected_at 의 행이 이미 있으면 즉시 return.
"""

from __future__ import annotations

import logging
from datetime import datetime, time, timedelta

import requests
from sqlalchemy import func, select

from collectors._http import build_session, polite_sleep
from collectors.fan_collector import _fetch_counts
from db.connection import get_session
from db.models import NewProduct, ProductLike

logger = logging.getLogger(__name__)

LIKE_URL = "https://like.musinsa.com/like/api/v2/liketypes/goods/counts"
BATCH_SIZE = 200
TARGET_DAYS = 28


def _select_target_products(session, now: datetime) -> list[str]:
    first_batch = (
        select(NewProduct.brand_id, func.min(NewProduct.first_seen_at).label("first_at"))
        .group_by(NewProduct.brand_id)
        .subquery()
    )
    return list(
        session.execute(
            select(NewProduct.product_id)
            .distinct()
            .join(first_batch, first_batch.c.brand_id == NewProduct.brand_id)
            .where(
                NewProduct.first_seen_at >= now - timedelta(days=TARGET_DAYS),
                NewProduct.first_seen_at > first_batch.c.first_at,
            )
            .order_by(NewProduct.product_id)
        ).scalars()
    )


def _collected_today(session, now: datetime) -> bool:
    start = datetime.combine(now.date(), time.min)
    return (
        session.execute(
            select(ProductLike.product_id).where(ProductLike.collected_at >= start).limit(1)
        ).first()
        is not None
    )


def _fetch_all(http: requests.Session, product_ids: list[str]) -> dict[str, int]:
    """상품 번호 → 좋아요 수. 일부 요청이 실패하면 나머지만 반환, 하나도 못 받으면 예외."""
    likes: dict[str, int] = {}
    failures = 0
    for i in range(0, len(product_ids), BATCH_SIZE):
        if i > 0:
            polite_sleep()
        try:
            likes.update(_fetch_counts(http, product_ids[i : i + BATCH_SIZE], LIKE_URL))
        except Exception:
            failures += 1
            logger.exception("product_likes: batch failed start=%d", i)
    if not likes:
        raise RuntimeError(f"product_likes: no like counts received (failures={failures})")
    logger.info("product_likes: received=%d/%d failures=%d", len(likes), len(product_ids), failures)
    return likes


def collect_product_likes() -> int:
    """반환값은 insert 된 행 수."""
    now = datetime.now()
    with get_session() as session:
        if _collected_today(session, now):
            logger.info("product_likes: skip — already collected today")
            return 0
        product_ids = _select_target_products(session, now)

    if not product_ids:
        logger.warning("product_likes: no target products")
        return 0

    with build_session() as http:
        likes = _fetch_all(http, product_ids)

    rows = [
        {"product_id": pid, "like_count": cnt, "collected_at": now} for pid, cnt in likes.items()
    ]
    with get_session() as session:
        session.bulk_insert_mappings(ProductLike, rows)

    logger.info("product_likes: inserted=%d", len(rows))
    return len(rows)


if __name__ == "__main__":
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
    )
    collect_product_likes()
```

`fan_collector._fetch_counts`: 시그니처에 `url: str = FAN_URL`을 더하고 `http.post(url, ...)`로 바꾼다.

`models.py`: `BrandSnapMention` 앞에

```python
class ProductLike(Base):
    __tablename__ = "product_likes"

    collected_at: Mapped[datetime] = mapped_column(DateTime, primary_key=True)
    product_id: Mapped[str] = mapped_column(String(100), primary_key=True)
    like_count: Mapped[int] = mapped_column(Integer, nullable=False)
```

`BrandSnapMention`의 `snap_view_sum` 뒤에 `organic_mention_count: Mapped[int | None] = mapped_column(Integer)`.

`main.py`: import, `ONE_SHOT_JOBS["product_likes"]`, `job_product_likes()`, 스케줄러 `CronTrigger(hour=0, minute=22)`.

`crawler.yml`: cron, case문, 선택지에 `product_likes` 추가.

- [ ] **Step 4: 통과를 확인한다** — `.venv/bin/python -m pytest tests/unit -q` → 전부 통과

- [ ] **Step 5: 일회용 PostgreSQL로 확인한다**
  - 이전 커밋의 `init.sql` + 마이그레이션 2회 → 오류 없음, 새 `init.sql`과 열 구성이 같음
  - 첫 수집분·28일 이전 상품 제외, 카테고리 중복 1회
  - 두 번 실행하면 두 번째는 0행

- [ ] **Step 6: 커밋** — `feat(crawler): 신상품 좋아요 수 일별 수집 추가`

### Task 2: 스냅 광고 구분

**Files:**
- Create: `tests/unit/test_snap_aggregate.py`
- Modify: `crawler/collectors/snap_collector.py`

**Interfaces:**
- Consumes: Task 1의 열 `organic_mention_count`.
- Produces: `_is_organic(snap: dict) -> bool`, `_aggregate(snaps: list[dict], goods_brand_map: dict[str, str]) -> dict[str, dict]`.

- [ ] **Step 1: 실패하는 테스트를 쓴다** — `tests/unit/test_snap_aggregate.py`

```python
"""snap_collector 집계 단위 테스트 (DB·네트워크 불필요).

    .venv/bin/python -m pytest tests/unit/test_snap_aggregate.py -v
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "crawler"))

from collectors.snap_collector import _aggregate, _is_organic  # noqa: E402


def snap(rank=1, kind="USER_SNAP", content="", tags=(), goods=("g1",), likes=1, views=10):
    return {
        "id": f"s{rank}",
        "contentType": kind,
        "detail": {"content": content},
        "tags": [{"name": t} for t in tags],
        "goods": [{"goodsNo": g} for g in goods],
        "ranking": {"rank": rank},
        "aggregations": {"likeCount": likes, "viewCount": views},
    }


@pytest.mark.parametrize(
    ("s", "expected"),
    [
        (snap(content="오늘의 코디", tags=["꾸안꾸"]), True),
        (snap(tags=["광고"]), False),
        (snap(content="제품을 제공받아 작성했습니다"), False),
        (snap(content="#협찬"), False),
        (snap(kind="BRAND_SNAP"), False),
        (snap(kind="CODISHOP_SNAP"), False),
        ({"contentType": "USER_SNAP", "detail": None, "tags": None}, True),
    ],
)
def test_is_organic(s, expected):
    assert _is_organic(s) is expected


def test_aggregate_counts_ads_only_in_mention_count():
    agg = _aggregate(
        [
            snap(rank=3, goods=["g1", "g2"], likes=2, views=20),
            snap(rank=1, tags=["광고"], goods=["g1"], likes=5, views=50),
            snap(rank=7, kind="BRAND_SNAP", goods=["g3"]),
        ],
        {"g1": "가", "g2": "가", "g3": "나"},
    )

    assert agg["가"] == {
        "mention_count": 2,          # g1·g2 는 같은 브랜드라 스냅당 1회
        "organic_mention_count": 1,
        "best_rank": 1,
        "like_sum": 7,
        "view_sum": 70,
        "top_snap_id": "s1",
    }
    assert agg["나"]["mention_count"] == 1
    assert agg["나"]["organic_mention_count"] == 0


def test_aggregate_ignores_unresolved_goods():
    assert _aggregate([snap(goods=["unknown"])], {}) == {}
```

- [ ] **Step 2: 실패를 확인한다** — `ImportError: _aggregate`

- [ ] **Step 3: 구현한다** — `collect_snap_mentions()`의 3번 블록(브랜드별 집계)을 아래 함수로 옮기고 `agg = _aggregate(snaps, goods_brand_map)`로 호출한다. 저장 행에 `"organic_mention_count": a["organic_mention_count"]`를 넣는다.

```python
# 광고·협찬 표시. 표시하지 않은 광고는 걸러내지 못한다.
AD_MARKERS = ("광고", "협찬", "제공받")


def _is_organic(snap: dict) -> bool:
    """유저가 올렸고 광고·협찬 표시가 없는 스냅인가."""
    if snap.get("contentType") != "USER_SNAP":
        return False
    texts = [(snap.get("detail") or {}).get("content") or ""]
    texts += [t.get("name") or "" for t in snap.get("tags") or []]
    return not any(marker in text for text in texts for marker in AD_MARKERS)


def _aggregate(snaps: list[dict], goods_brand_map: dict[str, str]) -> dict[str, dict]:
    """브랜드 이름별 언급 집계. 한 스냅에 같은 브랜드 상품이 여러 개여도 1회만 센다."""
    agg: dict[str, dict] = defaultdict(lambda: {
        "mention_count": 0,
        "organic_mention_count": 0,
        "best_rank": 9999,
        "like_sum": 0,
        "view_sum": 0,
        "top_snap_id": None,
    })

    for snap in snaps:
        rank = snap.get("ranking", {}).get("rank") or 9999
        snap_id = str(snap.get("id") or "")
        agg_data = snap.get("aggregations") or {}
        likes = int(agg_data.get("likeCount") or 0)
        views = int(agg_data.get("viewCount") or 0)
        organic = _is_organic(snap)

        # 스냅 내 브랜드 중복 제거
        seen_in_snap: set[str] = set()
        for g in snap.get("goods", []):
            gno = str(g.get("goodsNo") or "").strip()
            bname = goods_brand_map.get(gno)
            if not bname or bname in seen_in_snap:
                continue
            seen_in_snap.add(bname)
            a = agg[bname]
            a["mention_count"] += 1
            a["organic_mention_count"] += organic
            a["like_sum"] += likes
            a["view_sum"] += views
            if rank < a["best_rank"]:
                a["best_rank"] = rank
                a["top_snap_id"] = snap_id
    return agg
```

- [ ] **Step 4: 통과를 확인한다** — `.venv/bin/python -m pytest tests/unit -q` → 전부 통과

- [ ] **Step 5: 일회용 PostgreSQL에 실제 수집 1회** — `python main.py --job snaps` → exit 0, 모든 행에서 `0 <= organic_mention_count <= mention_count`

- [ ] **Step 6: 로컬 문서를 고치고 커밋** — `feat(crawler): 스냅 언급 중 광고가 아닌 유저 언급을 따로 집계`

### 배포 (사용자 확인 후)

1. Neon에 마이그레이션 적용, `grafana_ro`가 `product_likes`를 읽을 수 있는지 확인
2. main 병합·push
3. Actions에서 `product_likes`를 수동 실행하고 행 수 확인
