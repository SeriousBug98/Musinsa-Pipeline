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
