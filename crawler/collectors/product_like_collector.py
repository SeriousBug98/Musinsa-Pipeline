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
