package com.musinsa.processor.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.musinsa.processor.dto.FanRawDto;
import java.util.Map;
import java.util.stream.Collectors;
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

/** fan_growth 집계 native SQL 테스트 — 일회용 PostgreSQL 컨테이너 (NewProductRepositoryTest 와 같은 방식). */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class BrandFanRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../db/init.sql"), "/docker-entrypoint-initdb.d/init.sql");

    private static final double BASE = 100_000;

    @Autowired
    private BrandFanRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void steadyGrowthReturnsDailyRate() {
        long steady = brand("steady");
        for (int day = 0; day <= 13; day++) {
            fans(steady, day, BASE * Math.exp(0.01 * (13 - day)));
        }

        assertThat(growth().get(steady)).isCloseTo(0.01, within(1e-4));
    }

    /** 초반에 크게 늘었어도 최근 5일 동안 멈췄으면 성장 중이 아니다. */
    @Test
    void stalledBrandGetsRecentSpeed() {
        long stalled = brand("stalled");
        for (int day = 6; day <= 13; day++) {
            fans(stalled, day, BASE * Math.exp(0.05 * (13 - day)));
        }
        for (int day = 0; day <= 5; day++) {
            fans(stalled, day, BASE * 1.5);
        }

        assertThat(growth().get(stalled)).isCloseTo(0.0, within(1e-9));
    }

    /** 최근 며칠만 급등한 브랜드는 14일 평균 속도(더 느린 쪽)를 받는다. */
    @Test
    void recentSpikeGetsFullWindowSpeed() {
        long spike = brand("spike");
        for (int day = 5; day <= 13; day++) {
            fans(spike, day, BASE);
        }
        for (int day = 0; day <= 4; day++) {
            fans(spike, day, BASE * Math.exp(0.05 * (5 - day)));
        }

        assertThat(growth().get(spike)).isCloseTo(0.25 / 13, within(1e-4));
    }

    /** 최근 수집이 2일뿐이면 최근 속도를 믿지 않고 14일 속도를 쓴다. */
    @Test
    void sparseRecentDaysFallBackToFullWindowSpeed() {
        long sparse = brand("sparse");
        for (int day = 6; day <= 13; day++) {
            fans(sparse, day, BASE * Math.exp(0.02 * (13 - day)));
        }
        double plateau = BASE * Math.exp(0.02 * 8);
        fans(sparse, 5, plateau);
        fans(sparse, 4, plateau);

        assertThat(growth().get(sparse)).isCloseTo(0.16 / 9, within(1e-4));
    }

    @Test
    void excludesTooFewDaysAndTooFewFans() {
        long fewDays = brand("few-days");
        for (int day = 0; day <= 2; day++) {
            fans(fewDays, day, BASE);
        }
        long fewFans = brand("few-fans");
        for (int day = 0; day <= 13; day++) {
            fans(fewFans, day, 499);
        }

        assertThat(growth()).doesNotContainKeys(fewDays, fewFans);
    }

    private Map<Long, Double> growth() {
        return repository.aggregateFanGrowth(4, 500, 5, 3).stream()
                .collect(Collectors.toMap(FanRawDto::getBrandId, FanRawDto::getFanGrowth));
    }

    private long brand(String code) {
        return jdbc.queryForObject(
                "INSERT INTO brands (musinsa_brand_id, name, joined_at) VALUES (?, ?, NOW()) RETURNING id",
                Long.class, code, code);
    }

    /** daysAgo 일 전 자정에 수집된 팬수. */
    private void fans(long brandId, int daysAgo, double count) {
        jdbc.update("""
                INSERT INTO brand_fans (brand_id, fan_count, collected_at)
                VALUES (?, ?, date_trunc('day', NOW()) - ? * INTERVAL '1 day')
                """, brandId, (int) Math.round(count), daysAgo);
    }
}
