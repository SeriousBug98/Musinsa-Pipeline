"""브랜드 목록 수집기.

무신사의 정적 브랜드 목록 JSON을 받아 `brands` 테이블에 upsert 한다.
- 적재 대상은 `subCategoryList` 에 "스트릿캐주얼" 이 포함된 브랜드 + config/tracked_brands.yaml 의 브랜드.
  (무신사 분류가 스트릿캐주얼이 아니어도 직접 고른 브랜드는 수집)
- `musinsa_brand_id` 기준 충돌 시 name / english_name / link_url / is_active 갱신
- `joined_at` 은 최초 insert 시점의 값을 보존 (덮어쓰지 않음)
- `is_tracked` 는 tracked_brands.yaml 이 유일한 진실 원천 — 매 실행마다 yaml 과 동일하게 맞춘다
  (API/웹 UI 로 토글해도 다음 실행 때 yaml 기준으로 되돌아감)
- `is_excluded` 는 excluded_brands.yaml 이 유일한 진실 원천 — 같은 방식으로 매 실행마다 맞춘다 (추적과 겹치면 추적 우선)
"""

from __future__ import annotations

import logging
from datetime import datetime
from pathlib import Path
from typing import Iterable

import requests
import yaml
from sqlalchemy import update
from sqlalchemy.dialects.postgresql import insert as pg_insert

from db.connection import get_session
from db.models import Brand

logger = logging.getLogger(__name__)

BRAND_LIST_URL = "https://static.msscdn.net/display/brand/brand-list.json"
USER_AGENT = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)
REQUEST_TIMEOUT = 30

# brand-list.json 응답의 subCategoryList 안에 이 정확한 문자열이 포함된 브랜드만 적재.
# 표기 확인: 2026-05 응답 기준 띄어쓰기 없는 '스트릿캐주얼' 로 통일됨.
STREET_CASUAL_LABEL = "스트릿캐주얼"

# joined_at 을 응답에서 파싱하지 못한 브랜드용 sentinel.
# 분석 단계의 "신규 입점 30일 이내" 규칙에 잘못 걸리지 않도록 충분히 과거로 둔다.
UNKNOWN_JOINED_AT = datetime(1970, 1, 1)

TRACKED_BRANDS_PATH = Path(__file__).resolve().parent.parent / "config" / "tracked_brands.yaml"
EXCLUDED_BRANDS_PATH = Path(__file__).resolve().parent.parent / "config" / "excluded_brands.yaml"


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


def _fetch_brand_list() -> dict | list:
    headers = {"User-Agent": USER_AGENT, "Accept": "application/json"}
    resp = requests.get(BRAND_LIST_URL, headers=headers, timeout=REQUEST_TIMEOUT)
    resp.raise_for_status()
    return resp.json()


def _iter_brand_entries(payload) -> Iterable[dict]:
    """응답이 초성/알파벳 그룹 dict 형태든, 평탄한 list 형태든 모두 처리한다."""
    root = payload.get("data", payload) if isinstance(payload, dict) else payload
    if isinstance(root, dict):
        for group in root.values():
            if isinstance(group, list):
                for item in group:
                    if isinstance(item, dict):
                        yield item
    elif isinstance(root, list):
        for item in root:
            if isinstance(item, dict):
                yield item


def _parse_joined_at(raw) -> datetime | None:
    if raw in (None, ""):
        return None
    if isinstance(raw, (int, float)):
        ts = raw / 1000 if raw > 1e12 else raw
        try:
            return datetime.fromtimestamp(ts)
        except (ValueError, OSError):
            return None
    if isinstance(raw, str):
        s = raw.strip().replace("T", " ")
        for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d", "%Y%m%d", "%Y/%m/%d"):
            try:
                return datetime.strptime(s[: len(fmt) + 4], fmt)
            except ValueError:
                continue
    return None


def _pick(entry: dict, *keys: str):
    for k in keys:
        v = entry.get(k)
        if v not in (None, ""):
            return v
    return None


def _is_street_casual(entry: dict) -> bool:
    sub = entry.get("subCategoryList")
    if not isinstance(sub, list):
        return False
    return STREET_CASUAL_LABEL in sub


def _normalize(entry: dict) -> dict | None:
    musinsa_id = _pick(entry, "id", "brandId", "brandLinkUrl", "linkUrl", "brand")
    name = _pick(entry, "name", "brandName", "korName", "kor_name")
    if not musinsa_id or not name:
        return None

    english_name = _pick(
        entry,
        "engName",
        "eng_name",
        "brandEngName",
        "englishName",
        "brandEnglishName",
    )
    link_url = _pick(entry, "link_url", "linkUrl", "brandLinkUrl", "url")
    if link_url and not str(link_url).startswith("http"):
        link_url = f"https://www.musinsa.com/brand/{link_url}"

    joined_at = (
        _parse_joined_at(_pick(entry, "joinDate", "joined_at", "joinedAt"))
        or _parse_joined_at(_pick(entry, "registerDate", "regDate", "createdAt"))
        or UNKNOWN_JOINED_AT
    )

    return {
        "musinsa_brand_id": str(musinsa_id),
        "name": str(name).strip(),
        "english_name": str(english_name).strip() if english_name else None,
        "link_url": link_url,
        "joined_at": joined_at,
    }


def _upsert_brands(rows: list[dict]) -> int:
    for row in rows:
        row["is_tracked"] = False  # 신규 브랜드 기본값; 기존 브랜드는 conflict 시 미갱신
        row["is_active"] = True

    stmt = pg_insert(Brand).values(rows)
    stmt = stmt.on_conflict_do_update(
        index_elements=["musinsa_brand_id"],
        set_={
            "name": stmt.excluded.name,
            "english_name": stmt.excluded.english_name,
            "link_url": stmt.excluded.link_url,
            "is_active": stmt.excluded.is_active,
            # is_tracked, joined_at, created_at 은 의도적으로 보존
        },
    )
    with get_session() as session:
        session.execute(stmt)
    return len(rows)


def _sync_flag(column, ids: set[str]) -> int:
    """Brand 의 boolean 플래그(is_tracked / is_excluded)를 yaml 목록과 일치시킨다. 반환값은 값이 바뀐 행 수."""
    want = Brand.musinsa_brand_id.in_(ids)
    stmt = update(Brand).where(column.is_distinct_from(want)).values({column.key: want})
    with get_session() as session:
        return session.execute(stmt).rowcount


def collect_brand_list() -> int:
    """브랜드 목록을 수집해 upsert 한다. 반환값은 upsert 한 행 수."""
    tracked_ids = _load_ids(TRACKED_BRANDS_PATH, "tracked_brands")
    excluded_ids = _effective_excluded(tracked_ids, _load_ids(EXCLUDED_BRANDS_PATH, "excluded_brands"))
    logger.info("brand_list: fetching %s", BRAND_LIST_URL)
    payload = _fetch_brand_list()

    rows: list[dict] = []
    seen: set[str] = set()
    total = 0
    filtered_out = 0
    skipped = 0
    tracked_extra = 0
    for entry in _iter_brand_entries(payload):
        total += 1
        norm = _normalize(entry)
        is_tracked = norm is not None and norm["musinsa_brand_id"] in tracked_ids
        street = _is_street_casual(entry)
        if not street and not is_tracked:
            filtered_out += 1
            continue
        if norm is None:
            skipped += 1
            continue
        if norm["musinsa_brand_id"] in seen:
            continue
        seen.add(norm["musinsa_brand_id"])
        rows.append(norm)
        if not street:
            tracked_extra += 1

    logger.info(
        "brand_list: filter total=%d street_casual=%d tracked_extra=%d filtered_out=%d skipped=%d",
        total,
        len(rows) - tracked_extra,
        tracked_extra,
        filtered_out,
        skipped,
    )
    unknown = tracked_ids - seen
    if unknown:
        logger.warning("brand_list: tracked_brands.yaml 의 ID 가 무신사 목록에 없음: %s", sorted(unknown))

    if not rows:
        logger.warning("brand_list: no street-casual brands matched")
        return 0

    upserted = _upsert_brands(rows)
    changed = _sync_flag(Brand.is_tracked, tracked_ids)
    excluded_changed = _sync_flag(Brand.is_excluded, excluded_ids)
    logger.info(
        "brand_list: upserted=%d tracked=%d tracked_changed=%d excluded=%d excluded_changed=%d",
        upserted, len(tracked_ids), changed, len(excluded_ids), excluded_changed,
    )
    return upserted


if __name__ == "__main__":
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
    )
    collect_brand_list()
