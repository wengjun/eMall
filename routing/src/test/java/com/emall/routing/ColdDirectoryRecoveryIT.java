package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@EnabledIf("dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "emall.internal.operations-token=recovery-token",
                "emall.security.auth.enabled=false", "spring.cloud.nacos.discovery.enabled=false"})
class ColdDirectoryRecoveryIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withDatabaseName("emall_routing");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);
    @LocalServerPort
    int port;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcTemplate sql;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();
        if (!available && Boolean.getBoolean("emall.integration.require-docker")) {
            throw new IllegalStateException("Docker is required for directory recovery verification");
        }
        return available;
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", REDIS::getFirstMappedPort);
    }

    @Test
    void cacheLossAndDirectoryOutageCannotReassignRequestsAndRebuildResumesAfterRestart() {
        var client = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShardRoutingAutoConfiguration.class))
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(StringRedisTemplate.class, () -> redis).withPropertyValues("spring.application.name=order",
                        "emall.sharding.enabled=true", "emall.internal.operations-token=recovery-token",
                        "emall.sharding.route-directory.endpoint=http://127.0.0.1:" + port);
        var keys = List.of("emall:shard-route:order-request:" + ShardRouteIndex.lookupHash("checkout"),
                "emall:shard-route:order-id:" + ShardRouteIndex.lookupHash("9001"));
        client.run(ctx -> {
            var index = ctx.getBean(ShardRouteIndex.class);
            index.claimRetainedOwner("order-request", "checkout", 71L);
            index.bindUnique("order-id", "9001", 71L);
            assertThat(redis.delete(keys)).isEqualTo(2L);
        });
        sql.execute("RENAME TABLE global_shard_route TO unavailable_directory");
        try {
            client.run(ctx -> {
                var index = ctx.getBean(ShardRouteIndex.class);
                assertThatThrownBy(() -> index.resolveRequired("order-id", "9001", 9999)).isInstanceOfSatisfying(
                        BusinessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
                assertThatThrownBy(() -> index.claimRetainedOwner("order-request", "checkout", 72L))
                        .isInstanceOfSatisfying(BusinessException.class,
                                ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
            });
        } finally {
            sql.execute("RENAME TABLE unavailable_directory TO global_shard_route");
        }
        var cursor = new java.util.concurrent.atomic.AtomicReference<String>();
        client.run(ctx -> {
            var page = ctx.getBean(ShardRouteIndex.class).rebuildCache(null, 1);
            assertThat(page.rebuilt()).isOne();
            assertThat(page.complete()).isFalse();
            cursor.set(page.nextCursor());
        });
        client.run(ctx -> {
            var index = ctx.getBean(ShardRouteIndex.class);
            var page = index.rebuildCache(cursor.get(), 1);
            assertThat(page.rebuilt()).isOne();
            assertThat(page.complete()).isTrue();
            for (String key : keys) {
                assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isPositive();
            }
            assertThat(index.resolveRequired("order-id", "9001", 9999)).isEqualTo(71);
            assertThatThrownBy(() -> index.claimRetainedOwner("order-request", "checkout", 72L)).isInstanceOfSatisfying(
                    BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        });
    }
}
