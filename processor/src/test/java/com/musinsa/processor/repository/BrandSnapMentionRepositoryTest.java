package com.musinsa.processor.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.musinsa.processor.dto.SnapRawDto;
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

/** snap_buzz 집계 native SQL 테스트 — 일회용 PostgreSQL 컨테이너 (NewProductRepositoryTest 와 같은 방식). */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class BrandSnapMentionRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../db/init.sql"), "/docker-entrypoint-initdb.d/init.sql");

    private static final double DECAY_LAMBDA = 0.231;

    @Autowired
    private BrandSnapMentionRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    /** 스냅은 저녁에 수집되고 스코어링은 그 전에 돈다 — 아직 수집 안 된 오늘을 버즈 0 으로 채우면 안 된다. */
    @Test
    void steadyBrandHasZeroSlopeWhenTodayIsNotCollectedYet() {
        long steady = brand("steady");
        for (int day = 1; day <= 12; day++) {
            mention(steady, day, 12);
        }

        assertThat(slopes().get(steady)).isCloseTo(0.0, within(1e-6));
    }

    @Test
    void steadyBrandHasZeroSlopeWhenOneDayWasCollectedTwice() {
        long steady = brand("steady");
        for (int day = 0; day <= 12; day++) {
            mention(steady, day, 0);
        }
        mention(steady, 1, 5);   // 같은 날 두 번째 수집: 하루치로 합쳐야 한다
        long other = brand("other");
        for (int day = 0; day <= 12; day++) {
            mention(other, day, 0);   // 두 번째 수집에는 안 나온 브랜드 → 그날 버즈는 절반
        }

        Map<Long, Double> slopes = slopes();
        assertThat(slopes.get(steady)).isCloseTo(0.0, within(1e-6));
        assertThat(slopes.get(other)).isLessThan(0.0);
    }

    /** 수집은 됐는데 그 브랜드만 없던 날은 여전히 0 — 새로 뜬 브랜드가 높은 기울기를 받는다. */
    @Test
    void newlyAppearingBrandHasPositiveSlope() {
        long steady = brand("steady");
        for (int day = 1; day <= 12; day++) {
            mention(steady, day, 12);
        }
        long rising = brand("rising");
        for (int day = 1; day <= 3; day++) {
            mention(rising, day, 12);
        }

        assertThat(slopes().get(rising)).isGreaterThan(0.1);
    }

    private Map<Long, Double> slopes() {
        return repository.aggregateSnapBuzz(3, DECAY_LAMBDA).stream()
                .collect(Collectors.toMap(SnapRawDto::getBrandId, SnapRawDto::getSnapSlope));
    }

    private long brand(String code) {
        return jdbc.queryForObject(
                "INSERT INTO brands (musinsa_brand_id, name, joined_at) VALUES (?, ?, NOW()) RETURNING id",
                Long.class, code, code);
    }

    /** daysAgo 일 전 자정 + hour 시에 수집된 언급. */
    private void mention(long brandId, int daysAgo, int hour) {
        jdbc.update("""
                INSERT INTO brand_snap_mentions (brand_id, brand_name, mention_count, best_rank, collected_at)
                VALUES (?, 'b', 2, 51, date_trunc('day', NOW()) - ? * INTERVAL '1 day' + ? * INTERVAL '1 hour')
                """, brandId, daysAgo, hour);
    }
}
