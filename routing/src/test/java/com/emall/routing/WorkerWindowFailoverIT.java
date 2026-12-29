package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.id.SnowflakeIdAutoConfiguration;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.id.WorkerWindowAuthority;
import com.emall.common.id.WorkerWindowAuthority.Window;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.RedisContractCache;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "emall.internal.operations-token=worker-window-test",
                "emall.security.auth.enabled=false", "spring.cloud.nacos.discovery.enabled=false"})
@DirtiesContext
class WorkerWindowFailoverIT {
    private static final String KEY = "emall:id:worker:77";
    @TempDir
    static Path primaryDir;
    @TempDir
    static Path replicaDir;
    @TempDir
    static Path mysqlDir;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> mysqlDir, false);
    @RegisterExtension
    static final RedisContractCache PRIMARY = new RedisContractCache(() -> primaryDir).onReplicationNetwork();
    @RegisterExtension
    static final RedisContractCache REPLICA = new RedisContractCache(() -> replicaDir).onReplicationNetwork();
    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate db;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        properties.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        properties.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
        properties.add("spring.data.redis.host", PRIMARY::host);
        properties.add("spring.data.redis.port", PRIMARY::port);
        properties.add("spring.data.redis.password", PRIMARY::password);
    }

    @Test
    void losingAnAcknowledgedRedisLeaseCannotGiveTwoIssuersTheSameWorkerWindow() throws Exception {
        var first = PRIMARY.openConnectionFactory();
        var second = REPLICA.openConnectionFactory();
        try (var connection = second.getConnection()) {
            var oldRedis = new StringRedisTemplate(first);
            var newRedis = new StringRedisTemplate(second);
            var server = connection.serverCommands();
            server.setConfig("masterauth", PRIMARY.password());
            server.replicaOf(PRIMARY.replicationHost(), PRIMARY.replicationPort());
            oldRedis.opsForValue().set("replication-check", "ready");
            await(() -> "ready".equals(newRedis.opsForValue().get("replication-check")));
            // Disconnect replication without promoting yet. The original writer stays
            // alive.
            server.setConfig("masterauth", "");
            server.replicaOf("127.0.0.1", 1);
            await(() -> "down".equals(server.info("replication").getProperty("master_link_status")));
            var oldApp = client().withBean(StringRedisTemplate.class, () -> oldRedis);
            var newApp = client().withBean(StringRedisTemplate.class, () -> newRedis);
            oldApp.run(old -> {
                var issuer = old.getBean(SnowflakeIdGenerator.class);
                long before = issuer.nextId();
                assertThat(issuer.workerId()).isEqualTo(77);
                assertThat(oldRedis.hasKey(KEY)).isTrue();
                assertThat(newRedis.hasKey(KEY)).isFalse();
                server.replicaOfNoOne();
                assertThat(server.info("replication").getProperty("role")).isEqualTo("master");
                newApp.run(replacement -> assertThatThrownBy(() -> replacement.getBean(SnowflakeIdGenerator.class))
                        .hasRootCauseMessage("Configured Snowflake worker ID is already leased: 77"));
                assertThat(newRedis.hasKey(KEY)).isFalse();
                assertThat(issuer.nextId()).isGreaterThan(before);
            });
            long end = db.queryForObject("SELECT end_ms FROM snowflake_worker_window WHERE worker_id=77", Long.class);
            await(() -> System.currentTimeMillis() >= end);
            newApp.run(replacement -> {
                var issuer = replacement.getBean(SnowflakeIdGenerator.class);
                assertThat(issuer.workerId()).isEqualTo(77);
                long epoch = java.time.Instant.parse("2024-01-01T00:00:00Z").toEpochMilli();
                long timestamp = (issuer.nextId() >>> 22) + epoch;
                assertThat(timestamp).isGreaterThanOrEqualTo(end);
            });
        } finally {
            second.destroy();
            first.destroy();
        }
    }

    @Test
    void simultaneousClaimsHaveOneWinnerAndLateRenewalsCannotReopenTheWindow() {
        assertThat(db.queryForObject("SELECT COUNT(*) FROM snowflake_worker_window", Integer.class)).isEqualTo(1024);
        client().run(ctx -> {
            var authority = ctx.getBean(WorkerWindowAuthority.class);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var start = new CountDownLatch(1);
                long now = System.currentTimeMillis();
                var left = new Window(12, UUID.randomUUID(), now, now + 2000);
                var right = new Window(12, UUID.randomUUID(), now, now + 2000);
                var a = pool.submit(() -> {
                    start.await();
                    return authority.reserve(left);
                });
                var b = pool.submit(() -> {
                    start.await();
                    return authority.reserve(right);
                });
                start.countDown();
                boolean won = a.get(10, TimeUnit.SECONDS);
                assertThat(b.get(10, TimeUnit.SECONDS)).isNotEqualTo(won);
                Window winner = won ? left : right;
                Window loser = won ? right : left;
                assertThat(authority.reserve(new Window(12, winner.holder(), now + 1, now + 3000))).isTrue();
                assertThat(authority.reserve(winner)).isFalse();
                assertThat(authority.reserve(new Window(12, loser.holder(), now + 2999, now + 4000))).isFalse();
                assertThat(authority.reserve(new Window(12, loser.holder(), now + 3000, now + 4000))).isTrue();
                assertThat(authority.reserve(new Window(12, winner.holder(), now + 10, now + 5000))).isFalse();
            } finally {
                pool.shutdownNow();
            }
        });
        client().withPropertyValues("emall.internal.operations-token=wrong").run(ctx -> {
            var authority = ctx.getBean(WorkerWindowAuthority.class);
            long now = System.currentTimeMillis();
            assertThatThrownBy(() -> authority.reserve(new Window(13, UUID.randomUUID(), now, now + 5000)))
                    .isInstanceOf(HttpClientErrorException.class);
            assertThat(db.queryForObject("SELECT revision FROM snowflake_worker_window WHERE worker_id=13", Long.class))
                    .isZero();
        });
    }

    private ApplicationContextRunner client() {
        return new ApplicationContextRunner()
                .withConfiguration(
                        AutoConfigurations.of(ShardRoutingAutoConfiguration.class, SnowflakeIdAutoConfiguration.class))
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withPropertyValues("spring.application.name=order", "emall.id.lease-enabled=true",
                        "emall.id.worker-id=77", "emall.id.lease-ttl=10s", "emall.id.renew-interval=3s",
                        "emall.internal.operations-token=worker-window-test",
                        "emall.sharding.route-directory.http.maintenance-timeout=6s",
                        "emall.sharding.route-directory.endpoint=http://127.0.0.1:" + port);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
