package com.anindra.path.gateway;

import com.anindra.path.repo.ClientKeyRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the real database the gateway deploys on.
 *
 * <p>The reservation guard is one conditional UPDATE, and whether concurrent requests can
 * overshoot depends on the database's locking semantics, not on the Java code. H2 and
 * Postgres do not share those semantics, so the promise is checked here under real
 * concurrency instead of trusting the H2 test.
 *
 * <p>Skipped when no container runtime is available; CI always has Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
class PostgresReservationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    private ApiKeyService apiKeys;

    @Autowired
    private ClientKeyRepository keys;

    @Autowired
    private Flyway flyway;

    private Long keyId;

    @BeforeEach
    void setUp() {
        keys.deleteAll();
        keyId = apiKeys.create("postgres-reservation", new BigDecimal("1.00"), 100).key().getId();
    }

    @Test
    void everyMigrationAppliesAndHibernateValidatesTheResult() {
        assertThat(flyway.info().current()).isNotNull();
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void concurrentReservationsCannotOvershootOnPostgres() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return apiKeys.reserve(keyId, new BigDecimal("0.10"));
                }));
            }
            start.countDown();

            int granted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    granted++;
                }
            }

            // 1.00 of credit, 0.10 per reservation: exactly ten may win, whichever ten.
            assertThat(granted).isEqualTo(10);
            assertThat(keys.findById(keyId).orElseThrow().getReservedUsd())
                    .isEqualByComparingTo("1.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void releasingRestoresTheBalanceOnPostgres() {
        assertThat(apiKeys.reserve(keyId, new BigDecimal("0.90"))).isTrue();
        apiKeys.release(keyId, new BigDecimal("0.90"));

        assertThat(keys.findById(keyId).orElseThrow().getReservedUsd())
                .isEqualByComparingTo("0.00");
        assertThat(apiKeys.reserve(keyId, new BigDecimal("0.90"))).isTrue();
    }
}
