package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.ShardRouteRecord;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false"})
@DirtiesContext
class ShardRouteDirectoryIT {
    private static final String HASH = "a".repeat(64);
    private static final String CONFLICT_HASH = "b".repeat(64);

    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Autowired
    private ShardRouteService service;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        registry.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        registry.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
    }

    @Test
    void concurrentPublicationsForTheSameOwnerKeepTheLaterDeadline() throws Exception {
        var writers = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                String hash = com.emall.common.sharding.ShardRouteIndex.lookupHash("concurrent-" + round);
                String namespace = "order-request";
                var base = Instant.now().truncatedTo(ChronoUnit.MICROS);
                var earlier = base.plus(Duration.ofDays(2));
                var later = base.plus(Duration.ofDays(30));
                if (round % 2 == 0) {
                    service.publish(namespace, hash, 9, base.plus(Duration.ofDays(1)));
                }
                var barrier = new CyclicBarrier(2);
                var shortWrite = writers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return service.publish(namespace, hash, 9, earlier);
                });
                var longWrite = writers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return service.publish(namespace, hash, 9, later);
                });
                assertThat(shortWrite.get(15, TimeUnit.SECONDS).covers(earlier)).isTrue();
                var winner = longWrite.get(15, TimeUnit.SECONDS);
                assertThat(winner.expiresAt()).isEqualTo(later);
                assertThat(service.resolve(namespace, hash)).contains(winner);
                assertThat(service.publish(namespace, hash, 9, earlier)).isEqualTo(winner);
            }
        } finally {
            writers.shutdownNow();
        }
    }

    @Test
    void persistsVersionedRoutesWithoutRedisAndFencesStaleDeletes() {
        Instant expiration = Instant.now().plus(Duration.ofDays(30));
        ShardRouteRecord created = service.bind("order-request", HASH, 1001L, expiration, true);
        ShardRouteRecord updated = service.bind("order-request", HASH, 1001L, expiration, true);

        assertThat(created.version()).isEqualTo(1L);
        assertThat(updated.version()).isEqualTo(2L);
        assertThat(service.resolve("order-request", HASH)).contains(updated);
        assertThat(service.removeIfOwned("order-request", HASH, 1001L, 1L)).isFalse();
        assertThat(service.removeIfOwned("order-request", HASH, 1001L, 2L)).isTrue();
        assertThat(service.resolve("order-request", HASH)).isEmpty();
    }

    @Test
    void onlyTheCurrentReservationCanPromoteOrChangeItsRetention() {
        String hash = "d".repeat(64);
        var reserved = service.reserveIfAbsent("payment-id", hash, 1001, Instant.now().plusSeconds(60));
        assertThatThrownBy(() -> service.reserveIfAbsent("payment-id", hash, 1001, reserved.expiresAt()))
                .isInstanceOf(BusinessException.class);
        var promoted = service.changeExpiryIfCurrent(reserved, null).orElseThrow();
        assertThat(service.changeExpiryIfCurrent(reserved, reserved.updatedAt())).isEmpty();
        var expired = service.changeExpiryIfCurrent(promoted, promoted.updatedAt()).orElseThrow();
        assertThat(service.changeExpiryIfCurrent(expired, null)).isEmpty();
        assertThat(service.resolve("payment-id", hash)).isEmpty();
    }

    @Test
    void rejectsUniqueRouteReassignmentAcrossEntities() {
        service.bind("order-id", CONFLICT_HASH, 1001L, null, true);

        assertThatThrownBy(() -> service.bind("order-id", CONFLICT_HASH, 2002L, null, true)).isInstanceOfSatisfying(
                BusinessException.class, exception -> assertThat(exception.errorCode()).isEqualTo(ErrorCode.CONFLICT));
    }
}
