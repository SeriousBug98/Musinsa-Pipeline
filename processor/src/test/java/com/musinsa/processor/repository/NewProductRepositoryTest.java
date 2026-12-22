package com.musinsa.processor.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.musinsa.processor.config.ScoringConfig;
import com.musinsa.processor.dto.ReviewVelocityRawDto;
import com.musinsa.processor.dto.SoldoutRawDto;
import com.musinsa.processor.service.ScoringService;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * 신상품 집계 native SQL 테스트 — db/init.sql 을 적용한 일회용 PostgreSQL 컨테이너에서 실행한다.
 * 접속 정보는 컨테이너가 덮어쓰므로 DB_* 환경변수(운영 DB)를 쓰지 않는다. Docker 가 없으면 건너뛴다.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnableConfigurationProperties(ScoringConfig.class)
@Import(ScoringService.class)
@Testcontainers(disabledWithoutDocker = true)
class NewProductRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../db/init.sql"), "/docker-entrypoint-initdb.d/init.sql");

    private static final int DAY = 24;
    private static final int HOLD_HOURS = 24;
    private static final double NO_SHRINKAGE = 0.0;   // 수축을 꺼서 브랜드 평균을 그대로 검증
    private static final double SHRINKAGE = 5.0;

    @Autowired
    private NewProductRepository repository;

    @Autowired
    private ScoringService scoringService;

    @Autowired
    private JdbcTemplate jdbc;

    private int productSeq;

    @Test
    void soldoutIgnoresProductsAlreadySoldOutWhenFirstSeen() {
        long brand = brandCollectedBefore("a");
        product(brand, 5 * DAY, null);
        product(brand, 5 * DAY, 5 * DAY);   // 발견한 순간 이미 품절 → "0시간 만에 품절"이 아님

        assertThat(soldout().get(brand)).isEqualTo(0.0);
    }

    @Test
    void soldoutIgnoresProductsFromBrandsFirstCollection() {
        long brand = newBrand("a");
        product(brand, 10 * DAY, 9 * DAY);   // 첫 수집에 딸려 온 기존 상품
        product(brand, 5 * DAY, null);       // 이후에 새로 나타난 상품

        assertThat(soldout().get(brand)).isEqualTo(0.0);
    }

    @Test
    void soldoutOmitsBrandsBelowMinProductCount() {
        long two = brandCollectedBefore("two");
        product(two, 5 * DAY, null);
        product(two, 5 * DAY, null);
        long three = brandCollectedBefore("three");
        product(three, 5 * DAY, null);
        product(three, 5 * DAY, null);
        product(three, 5 * DAY, null);

        assertThat(soldout(3)).containsOnlyKeys(three);
    }

    /** 수축 때문에 품절 0인 브랜드끼리 신상품이 적을수록 높은 점수를 받던 문제. */
    @Test
    void soldoutTiesBrandsWithNoSoldoutRegardlessOfProductCount() {
        long few = brandCollectedBefore("few");
        product(few, 5 * DAY, null);
        long many = brandCollectedBefore("many");
        product(many, 5 * DAY, null);
        product(many, 5 * DAY, null);
        product(many, 5 * DAY, null);
        long selling = brandCollectedBefore("selling");
        product(selling, 5 * DAY, 4 * DAY);

        Map<Long, Double> raw = soldout(1, SHRINKAGE);

        assertThat(raw.get(few)).isEqualTo(raw.get(many));
        assertThat(raw.get(selling)).isGreaterThan(raw.get(few));
    }

    @Test
    void reviewTiesBrandsWithNoGrowthRegardlessOfProductCount() {
        long few = brandCollectedBefore("few");
        reviewedProduct(few, 5 * DAY, null, 0);
        long many = brandCollectedBefore("many");
        reviewedProduct(many, 5 * DAY, null, 0);
        reviewedProduct(many, 5 * DAY, null, 0);
        reviewedProduct(many, 5 * DAY, null, 0);
        long growing = brandCollectedBefore("growing");
        reviewedProduct(growing, 5 * DAY, null, 10);

        Map<Long, Double> raw = review(1, SHRINKAGE);

        assertThat(raw.get(few)).isEqualTo(raw.get(many));
        assertThat(raw.get(growing)).isGreaterThan(raw.get(few));
    }

    @Test
    void reviewIgnoresProductsAlreadySoldOutWhenFirstSeen() {
        long brand = brandCollectedBefore("a");
        reviewedProduct(brand, 5 * DAY, null, 10);
        reviewedProduct(brand, 5 * DAY, 5 * DAY, 0);

        assertThat(review(1).get(brand)).isCloseTo(2.0, within(1e-6));   // 10개 / 5일
    }

    @Test
    void reviewIgnoresProductsFromBrandsFirstCollection() {
        long brand = newBrand("a");
        reviewedProduct(brand, 10 * DAY, null, 100);
        reviewedProduct(brand, 5 * DAY, null, 10);

        assertThat(review(1).get(brand)).isCloseTo(2.0, within(1e-6));
    }

    @Test
    void reviewOmitsBrandsBelowMinProductCount() {
        long two = brandCollectedBefore("two");
        reviewedProduct(two, 5 * DAY, null, 0);
        reviewedProduct(two, 5 * DAY, null, 0);
        long three = brandCollectedBefore("three");
        reviewedProduct(three, 5 * DAY, null, 0);
        reviewedProduct(three, 5 * DAY, null, 0);
        reviewedProduct(three, 5 * DAY, null, 0);

        assertThat(review(3)).containsOnlyKeys(three);
    }

    /** application.yml 의 min-product-count 가 실제 스코어링까지 전달되는지 (이름이 어긋나면 0 으로 바인딩돼 규칙이 꺼짐). */
    @Test
    void scoringRunAppliesConfiguredMinProductCount() {
        long two = brandCollectedBefore("two");
        reviewedProduct(two, 5 * DAY, null, 0);
        reviewedProduct(two, 5 * DAY, null, 0);
        long three = brandCollectedBefore("three");
        reviewedProduct(three, 5 * DAY, null, 0);
        reviewedProduct(three, 5 * DAY, null, 0);
        reviewedProduct(three, 5 * DAY, null, 0);

        scoringService.run();

        assertThat(jdbc.queryForList("SELECT brand_id FROM brand_scores", Long.class)).containsExactly(three);
    }

    private Map<Long, Double> soldout() {
        return soldout(1);
    }

    private Map<Long, Double> soldout(int minProductCount) {
        return soldout(minProductCount, NO_SHRINKAGE);
    }

    private Map<Long, Double> soldout(int minProductCount, double shrinkage) {
        return repository.aggregateSoldoutSpeed(HOLD_HOURS, shrinkage, minProductCount).stream()
                .collect(Collectors.toMap(SoldoutRawDto::getBrandId, SoldoutRawDto::getSoldoutRaw));
    }

    private Map<Long, Double> review(int minProductCount) {
        return review(minProductCount, NO_SHRINKAGE);
    }

    private Map<Long, Double> review(int minProductCount, double shrinkage) {
        return repository.aggregateReviewVelocity(HOLD_HOURS, shrinkage, minProductCount).stream()
                .collect(Collectors.toMap(ReviewVelocityRawDto::getBrandId, ReviewVelocityRawDto::getReviewVelocityRaw));
    }

    private long newBrand(String code) {
        return jdbc.queryForObject(
                "INSERT INTO brands (musinsa_brand_id, name, joined_at) VALUES (?, ?, NOW()) RETURNING id",
                Long.class, code, code);
    }

    /** 14일 창 밖에서 이미 첫 수집이 끝난 브랜드. */
    private long brandCollectedBefore(String code) {
        long brand = newBrand(code);
        product(brand, 40 * DAY, null);
        return brand;
    }

    private void product(long brandId, int seenHoursAgo, Integer soldOutHoursAgo) {
        insertProduct(brandId, seenHoursAgo, soldOutHoursAgo, null, null);
    }

    private void reviewedProduct(long brandId, int seenHoursAgo, Integer soldOutHoursAgo, int reviewGrowth) {
        insertProduct(brandId, seenHoursAgo, soldOutHoursAgo, 0, reviewGrowth);
    }

    private void insertProduct(
            long brandId, int seenHoursAgo, Integer soldOutHoursAgo, Integer firstReviews, Integer reviews) {
        jdbc.update("""
                INSERT INTO new_products
                    (brand_id, product_id, product_name, category_code, is_sold_out,
                     first_seen_at, sold_out_at, first_review_count, review_count)
                VALUES (?, ?, 'p', '001', ?,
                        NOW() - ? * INTERVAL '1 hour', NOW() - ?::int * INTERVAL '1 hour', ?, ?)
                """, brandId, "p" + productSeq++, soldOutHoursAgo != null,
                seenHoursAgo, soldOutHoursAgo, firstReviews, reviews);
    }
}
