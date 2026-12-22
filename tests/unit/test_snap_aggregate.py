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
