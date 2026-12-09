package com.anindra.path.gateway;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared-state stores against a real Valkey.
 *
 * <p>The in-memory stores prove the Java logic; only a real server proves the Lua scripts
 * are atomic, that two "replicas" see the same state, and that an OPEN entry or a permit
 * lease expires on its own when the replica that wrote it never comes back.
 *
 * <p>Skipped when no container runtime is available; CI always has Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class ValkeySharedStateTest {

    @Container
    static final GenericContainer<?> VALKEY =
            new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine"))
                    .withExposedPorts(6379);

    static LettuceConnectionFactory connection;
    static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connection = new LettuceConnectionFactory(VALKEY.getHost(), VALKEY.getMappedPort(6379));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void disconnect() {
        if (connection != null) {
            connection.destroy();
        }
    }

    @BeforeEach
    void flush() {
        try (RedisConnection server = connection.getConnection()) {
            server.serverCommands().flushAll();
        }
    }

    @Test
    void aCircuitOpenedOnOneReplicaIsVisibleOnAnother() {
        ValkeyCircuitBreakerStore replicaA = new ValkeyCircuitBreakerStore(redis, "path");
        ValkeyCircuitBreakerStore replicaB = new ValkeyCircuitBreakerStore(redis, "path");
        long now = System.currentTimeMillis();

        CircuitBreakerStore.Snapshot opened = null;
        for (int failure = 1; failure <= 5; failure++) {
            opened = replicaA.recordFailure(7L, 5, now, 30_000);
        }

        assertThat(opened).isNotNull();
        assertThat(opened.state()).isEqualTo(CircuitBreakerStore.State.OPEN);
        assertThat(replicaB.load(7L).state()).isEqualTo(CircuitBreakerStore.State.OPEN);
        assertThat(replicaB.load(7L).failures()).isEqualTo(5);
    }

    @Test
    void exactlyOneReplicaWinsTheHalfOpenProbe() {
        ValkeyCircuitBreakerStore replicaA = new ValkeyCircuitBreakerStore(redis, "path");
        ValkeyCircuitBreakerStore replicaB = new ValkeyCircuitBreakerStore(redis, "path");
        long now = System.currentTimeMillis();
        replicaA.open(8L, 5, now - 1, 30_000); // the OPEN window has already elapsed

        assertThat(replicaA.tryProbe(8L, now, 5_000)).isTrue();
        assertThat(replicaB.tryProbe(8L, now, 5_000)).isFalse();
        assertThat(replicaB.load(8L).state()).isEqualTo(CircuitBreakerStore.State.HALF_OPEN);
    }

    @Test
    void anOpenEntryExpiresEvenIfItsReplicaDies() throws Exception {
        ValkeyCircuitBreakerStore replicaA = new ValkeyCircuitBreakerStore(redis, "path");
        ValkeyCircuitBreakerStore replicaB = new ValkeyCircuitBreakerStore(redis, "path");
        replicaA.open(9L, 5, System.currentTimeMillis(), 300);

        assertThat(replicaB.load(9L).state()).isEqualTo(CircuitBreakerStore.State.OPEN);
        assertThat(await(() -> replicaB.load(9L).state() == CircuitBreakerStore.State.CLOSED))
                .isTrue();
    }

    @Test
    void aSuccessfulCallDeletesTheSharedState() {
        ValkeyCircuitBreakerStore replicaA = new ValkeyCircuitBreakerStore(redis, "path");
        replicaA.recordFailure(10L, 5, System.currentTimeMillis(), 30_000);

        replicaA.close(10L);

        assertThat(replicaA.load(10L).state()).isEqualTo(CircuitBreakerStore.State.CLOSED);
        assertThat(replicaA.snapshot()).doesNotContainKey(10L);
    }

    @Test
    void theRateLimitCounterIsSharedAcrossReplicas() {
        ValkeyRateLimitStore replicaA = new ValkeyRateLimitStore(redis, "path");
        ValkeyRateLimitStore replicaB = new ValkeyRateLimitStore(redis, "path");

        assertThat(replicaA.acquire("key:1", 2)).isZero();
        assertThat(replicaB.acquire("key:1", 2)).isZero();
        // Third call in the window, from either replica, is refused with a Retry-After.
        assertThat(replicaA.acquire("key:1", 2)).isPositive();
        assertThat(replicaB.acquire("key:1", 2)).isPositive();
        // An unlimited bucket ignores the counter entirely.
        assertThat(replicaA.acquire("key:2", 0)).isZero();
    }

    @Test
    void permitsAreSharedAcrossReplicasAndReleased() {
        ValkeyConcurrencyStore replicaA =
                new ValkeyConcurrencyStore(redis, "path", Duration.ofSeconds(30));
        ValkeyConcurrencyStore replicaB =
                new ValkeyConcurrencyStore(redis, "path", Duration.ofSeconds(30));

        assertThat(replicaA.tryAcquire("key:1", 2)).isTrue();
        assertThat(replicaB.tryAcquire("key:1", 2)).isTrue();
        assertThat(replicaA.tryAcquire("key:1", 2)).isFalse();
        assertThat(replicaB.inFlight("key:1")).isEqualTo(2);

        replicaA.release("key:1");
        assertThat(replicaB.tryAcquire("key:1", 2)).isTrue();
        assertThat(replicaA.inFlight("key:1")).isEqualTo(2);
    }

    @Test
    void aKilledPodsPermitExpiresWithItsLease() throws Exception {
        ValkeyConcurrencyStore store =
                new ValkeyConcurrencyStore(redis, "path", Duration.ofMillis(200));

        assertThat(store.tryAcquire("key:2", 1)).isTrue();
        assertThat(store.tryAcquire("key:2", 1)).isFalse();
        // The pod holding the permit is "dead": nothing releases it, only the lease can.
        assertThat(await(() -> store.tryAcquire("key:2", 1))).isTrue();
    }

    private static boolean await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25);
        }
        return false;
    }
}
