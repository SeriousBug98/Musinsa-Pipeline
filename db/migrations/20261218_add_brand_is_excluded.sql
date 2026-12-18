-- brands에 is_excluded 컬럼 추가 — 운영자가 리더보드에서 숨길 브랜드 표시
-- 진실 원천은 crawler/config/excluded_brands.yaml (brand_list 실행마다 동기화)
-- DEFAULT FALSE 로 기존 행 백필 → NOT NULL 충족, 무중단 적용 가능
ALTER TABLE brands
    ADD COLUMN IF NOT EXISTS is_excluded BOOLEAN NOT NULL DEFAULT FALSE;
