package com.musinsa.processor.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.musinsa.processor.dto.RankRawDto;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/** rank_change 집계 native SQL 테스트 — 일회용 PostgreSQL 컨테이너 (NewProductRepositoryTest 와 같은 방식). */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class BrandRankingRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../db/init.sql"), "/docker-entrypoint-initdb.d/init.sql");

    private static final int MIN_DAYS = 5;
    private static final double TAIL_TRIM = 0.15;
    private static final int LIST_SIZE = 200;

    @Autowired
    private BrandRankingRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void measuresLogRankShiftBetweenLastTwoWeeksAndTwoWeeksBefore() {
        long riser = brand("riser");
        ranks(riser, 14, 27, 100);
        ranks(riser, 0, 13, 50);
        listTails();

        assertThat(changes().get(riser)).isCloseTo(Math.log(2), within(1e-9));   // 순위가 절반 → ln 2
    }

    /** 며칠 튀었다 돌아오는 출렁임은 상승이 아니다. */
    @Test
    void ignoresBlipOfFewDays() {
        long blip = brand("blip");
        ranks(blip, 3, 27, 100);
        ranks(blip, 0, 2, 10);
        listTails();

        assertThat(changes().get(blip)).isCloseTo(0.0, within(1e-9));
    }

    @Test
    void omitsBrandWithoutEnoughDaysInEitherHalf() {
        long recentOnly = brand("recentOnly");
        ranks(recentOnly, 0, 17, 50);   // 이전 2주 관측 4일
        long enough = brand("enough");
        ranks(enough, 0, 18, 50);       // 이전 2주 관측 5일
        listTails();

        assertThat(changes()).containsKey(enough).doesNotContainKey(recentOnly);
    }

    /** API 가 리스트 끝에 임의 순서로 붙인 구간(하위 15%)은 관측으로 치지 않는다. */
    @Test
    void ignoresListTail() {
        long tail = brand("tail");
        ranks(tail, 0, 27, 180);
        listTails();

        assertThat(changes()).doesNotContainKey(tail);
    }

    private Map<Long, Double> changes() {
        Map<Long, Double> out = new HashMap<>();
        for (RankRawDto r : repository.aggregateRankChange(MIN_DAYS, TAIL_TRIM)) {
            out.put(r.getBrandId(), r.getRankChange());
        }
        return out;
    }

    private long brand(String code) {
        return jdbc.queryForObject(
                "INSERT INTO brands (musinsa_brand_id, name, joined_at) VALUES (?, ?, NOW()) RETURNING id",
                Long.class, code, code);
    }

    /** fromDaysAgo~toDaysAgo 매일 0시에 rank 로 기록. */
    private void ranks(long brandId, int fromDaysAgo, int toDaysAgo, int rank) {
        jdbc.update("""
                INSERT INTO brand_rankings (brand_id, rank, collected_at)
                SELECT ?, ?, date_trunc('day', NOW()) - g * INTERVAL '1 day' FROM generate_series(?::int, ?::int) g
                """, brandId, rank, fromDaysAgo, toDaysAgo);
    }

    /** 매일의 리스트 길이를 LIST_SIZE 로 채운다 (하위 15% 기준 = 170위). */
    private void listTails() {
        long filler = brand("filler");
        jdbc.update("""
                INSERT INTO brand_rankings (brand_id, rank, collected_at)
                SELECT ?, ?::int, d FROM (
                    SELECT date_trunc('day', NOW()) - g * INTERVAL '1 day' AS d FROM generate_series(0, 27) g
                ) days
                CROSS JOIN LATERAL generate_series(
                    1, ?::int - (SELECT COUNT(*) FROM brand_rankings r WHERE r.collected_at = days.d))
                """, filler, LIST_SIZE, LIST_SIZE);
    }
}
