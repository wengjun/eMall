package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.HttpShardRouteDirectory;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:route_http;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "spring.datasource.username=sa", "spring.datasource.password=",
                "spring.datasource.driver-class-name=org.h2.Driver", "spring.flyway.enabled=true",
                "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.enabled=false",
                "emall.security.auth.enabled=false", "emall.internal.operations-token=route-contract-token"})
class ShardRouteHttpContractIT {
    @LocalServerPort
    private int port;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate sql;

    @Test
    void committedPublicationCannotShortenARetryWindowOrStealAnOwner() {
        String url = "http://localhost:" + port;
        String hash = "9".repeat(64);
        var client = new HttpShardRouteDirectory(RestClient.builder(), url, "route-contract-token");
        var unauthorized = new HttpShardRouteDirectory(RestClient.builder(), url, "invalid");
        var expiry = Instant.now().plusSeconds(1200).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        assertThatThrownBy(() -> unauthorized.publish("order-request", hash, 41, expiry))
                .isInstanceOf(BusinessException.class);
        var original = client.publish("order-request", hash, 41, expiry);
        assertThat(original.expiresAt()).isEqualTo(expiry);
        assertThat(client.publish("order-request", hash, 41, expiry.minusSeconds(10))).isEqualTo(original);
        assertThatThrownBy(() -> client.publish("order-request", hash, 42, expiry.plusSeconds(1)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(client.resolve("order-request", hash)).contains(original);
        var extended = client.publish("order-request", hash, 41, expiry.plusSeconds(300));
        assertThat(extended.version()).isEqualTo(original.version() + 1);
        assertThat(extended.expiresAt()).isEqualTo(expiry.plusSeconds(300));
        assertThatThrownBy(() -> client.publish("order-request", hash, 41, Instant.EPOCH))
                .isInstanceOf(BusinessException.class);
        assertThat(client.resolve("order-request", hash)).contains(extended);
    }

    @Test
    void missingDirectoryTableCannotMasqueradeAsAnUnclaimedCoordinate() {
        var directory =
                new HttpShardRouteDirectory(RestClient.builder(), "http://localhost:" + port, "route-contract-token");
        String hash = "e".repeat(64);
        var original = directory.bind("order-request", hash, 41, null, true);
        sql.execute("ALTER TABLE global_shard_route RENAME TO unavailable_route");
        try {
            assertThatThrownBy(() -> directory.resolve("order-request", hash)).isInstanceOfSatisfying(
                    BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
            assertThatThrownBy(() -> directory.bind("order-request", hash, 42, null, true)).isInstanceOfSatisfying(
                    BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
        } finally {
            sql.execute("ALTER TABLE unavailable_route RENAME TO global_shard_route");
        }
        assertThat(directory.resolve("order-request", hash)).contains(original);
        assertThatThrownBy(() -> directory.bind("order-request", hash, 42, null, true)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
    }

    @Test
    void releaseOnlyExpiresTheErasedOwnerAndPreservesTheRevisionAcrossReuse() {
        String url = "http://localhost:" + port;
        String hash = "d".repeat(64);
        var client = new HttpShardRouteDirectory(RestClient.builder(), url, "route-contract-token");
        var original = client.bind("user-mobile", hash, 21, null, true);
        var unauthorized = new HttpShardRouteDirectory(RestClient.builder(), url, "invalid");
        assertThatThrownBy(() -> unauthorized.releaseErasedMobile(hash, 21)).isInstanceOf(BusinessException.class);
        assertThat(client.resolve("user-mobile", hash)).contains(original);
        assertThat(client.releaseErasedMobile(hash, 21)).isTrue();
        assertThat(client.releaseErasedMobile(hash, 21)).isFalse();
        var next = client.bind("user-mobile", hash, 22, null, true);
        assertThat(next.version()).isGreaterThan(original.version());
        assertThat(client.releaseErasedMobile(hash, 21)).isFalse();
        assertThat(client.resolve("user-mobile", hash)).contains(next);
    }

    @Test
    void erasureBeforeFirstRegistrationPreventsLateGrantsEvenAfterNumberReuse() {
        var client =
                new HttpShardRouteDirectory(RestClient.builder(), "http://localhost:" + port, "route-contract-token");
        String hash = "a".repeat(64);
        String historical = "b".repeat(64);
        var held = client.reserveIfAbsent("user-mobile", historical, 31, Instant.now().plusSeconds(120));
        assertThat(client.releaseErasedMobile(hash, 31)).isFalse();
        assertThat(client.changeExpiryIfCurrent(held, null)).isEmpty();
        assertThatThrownBy(() -> client.reserveIfAbsent("user-mobile", hash, 31, Instant.now().plusSeconds(120)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        var next = client.bind("user-mobile", hash, 32, null, true);
        assertThatThrownBy(() -> client.bind("user-mobile", hash, 31, null, false))
                .isInstanceOf(BusinessException.class);
        assertThat(client.resolve("user-mobile", hash)).contains(next);
        assertThat(client.releaseErasedMobile(hash, 32)).isTrue();
        assertThatThrownBy(() -> client.bind("user-mobile", hash, 31, null, true)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(client.releaseErasedMobile(historical, 31)).isTrue();
        assertThat(client.bind("order-id", hash, 31, null, true).shardKey()).isEqualTo(31);
    }

    @Test
    void reservesAndPromotesThroughTheRealEndpointAndRejectsStaleRevisions() {
        String url = "http://localhost:" + port;
        String hash = "c".repeat(64);
        var client = new HttpShardRouteDirectory(RestClient.builder(), url, "route-contract-token");
        var unauthorized = new HttpShardRouteDirectory(RestClient.builder(), url, "invalid");
        Instant expiry = Instant.now().plusSeconds(120);
        assertThatThrownBy(() -> unauthorized.reserveIfAbsent("order-id", hash, 17, expiry))
                .isInstanceOf(BusinessException.class);
        assertThat(client.resolve("order-id", hash)).isEmpty();
        var held = client.reserveIfAbsent("order-id", hash, 17, expiry);
        assertThatThrownBy(() -> client.reserveIfAbsent("order-id", hash, 17, expiry)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        var confirmed = client.changeExpiryIfCurrent(held, null).orElseThrow();
        assertThat(client.changeExpiryIfCurrent(held, held.createdAt())).isEmpty();
        assertThat(client.resolve("order-id", hash)).contains(confirmed);
        assertThat(client.changeExpiryIfCurrent(confirmed, confirmed.updatedAt())).isPresent();
        assertThat(client.resolve("order-id", hash)).isEmpty();
    }
}
