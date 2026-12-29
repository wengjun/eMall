package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.sharding.StaticVirtualShardPlacementProvider;
import com.emall.common.sharding.VirtualShardPlacementProvider;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.RedisContractCache;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "emall.internal.operations-token=recovery-token",
                "emall.security.auth.enabled=false", "spring.cloud.nacos.discovery.enabled=false"})
@DirtiesContext
class ColdDirectoryRecoveryIT {
    @TempDir
    static Path dbWork;
    @TempDir
    static Path redisWork;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> dbWork, false);
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> redisWork);
    @LocalServerPort
    int port;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcTemplate sql;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        properties.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        properties.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
        properties.add("spring.data.redis.host", REDIS::host);
        properties.add("spring.data.redis.port", REDIS::port);
        properties.add("spring.data.redis.password", REDIS::password);
    }

    @BeforeEach
    void resetTemporaryDirectory() {
        sql.update("DELETE FROM global_shard_route");
    }

    private ApplicationContextRunner client(String service) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShardRoutingAutoConfiguration.class))
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(StringRedisTemplate.class, () -> redis)
                .withPropertyValues("spring.application.name=" + service, "emall.sharding.enabled=true",
                        "emall.internal.operations-token=recovery-token",
                        "emall.sharding.route-directory.http.point-timeout=5s",
                        "emall.sharding.route-directory.http.maintenance-timeout=6s",
                        "emall.sharding.route-directory.endpoint=http://127.0.0.1:" + port);
    }

    @Test
    void cacheLossAndDirectoryOutageCannotReassignRequestsAndRebuildResumesAfterRestart() {
        var client = client("order");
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
            redis.opsForValue().set(keys.get(1), "72", java.time.Duration.ofMinutes(1));
            assertThat(index.rebuildCache(null, 10).rebuilt()).isZero();
            assertThat(redis.opsForValue().get(keys.get(1))).isEqualTo("72");
            var attempts = new java.util.ArrayList<Long>();
            assertThat(index.readById("order-id", 9001, owner -> {
                attempts.add(owner);
                return owner == 71 ? java.util.Optional.of(71L) : java.util.Optional.<Long>empty();
            }, Long::longValue)).contains(71L);
            assertThat(attempts).containsExactly(72L, 71L);
            assertThat(redis.opsForValue().get(keys.get(1))).isEqualTo("71");
            assertThatThrownBy(() -> index.claimRetainedOwner("order-request", "checkout", 72L)).isInstanceOfSatisfying(
                    BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        });
    }

    @Test
    void findsEveryHistoricalOrderAndPaymentAfterLosingAllRouteHints() {
        verifyHistory("order", "order_record", "SELECT user_id FROM order_record WHERE order_id=?", """
                INSERT INTO order_record(order_id,request_id,user_id,sku_id,quantity,unit_price,subtotal_amount,
                    discount_amount,payable_amount,currency,price_version,status,created_at,updated_at)
                VALUES(?,?,?,11,1,10,10,0,10,'CNY',1,'PAID','2024-01-01','2024-01-01')
                """);
        verifyHistory("payment", "payment_order", "SELECT order_id FROM payment_order WHERE payment_id=?", """
                INSERT INTO payment_order(payment_id,request_id,order_id,user_id,amount,channel,status,
                    order_confirmed,created_at,updated_at)
                VALUES(?,?,?,11,10,'TEST','SUCCEEDED',1,'2024-01-01','2024-01-01')
                """);
    }

    private void verifyHistory(String service, String table, String lookup, String insert) {
        var mysql = MYSQL.dataSource();
        String prefix = "history_" + service;
        String url = "jdbc:mysql://127.0.0.1:" + URI.create(mysql.getUrl().substring(5)).getPort() + "/";
        var admin = new JdbcTemplate(new DriverManagerDataSource(mysql.getUrl(), "root", mysql.getPassword()));
        var scripts =
                Path.of("..", service, "src", "main", "resources", "db", "migration").toAbsolutePath().normalize();
        var rows = new ArrayList<HistoryRow>();
        for (int shard = 0; shard < 2; shard++) {
            String schema = prefix + "_0" + shard;
            admin.execute("CREATE DATABASE " + schema);
            var db = new DriverManagerDataSource(url + schema, "root", mysql.getPassword());
            Flyway.configure().dataSource(db).locations("filesystem:" + scripts).load().migrate();
            var jdbc = new JdbcTemplate(db);
            for (int sequence = shard; sequence < 16; sequence += 2) {
                long orderId = 9007199254740994L + sequence;
                long id = service.equals("order") ? orderId : orderId + 100;
                long owner = service.equals("order") ? 1000L + sequence : orderId;
                jdbc.update(insert, id, service + "-" + id, owner);
                rows.add(new HistoryRow(id, owner,
                        "emall:shard-route:" + service + "-id:" + ShardRouteIndex.lookupHash(Long.toString(id))));
            }
        }
        String namespace = service + "-id";
        var topology = new ShardRoutingProperties();
        topology.setDatabasePrefix(prefix);
        topology.setMappingNamespace(service);
        topology.setDatabaseShardCount(2);
        topology.setEnabled(true);
        var business = client(service)
                .withBean(VirtualShardPlacementProvider.class, () -> new StaticVirtualShardPlacementProvider(topology))
                .withPropertyValues("emall.sharding.database-prefix=" + prefix, "emall.sharding.database-shard-count=2",
                        "emall.sharding.datasource.enabled=true", "emall.sharding.datasource.planned-max-replicas=1",
                        "emall.sharding.datasource.default-name=" + prefix + "_00",
                        "emall.sharding.datasource.jdbc-url-template=" + url + "{database}",
                        "emall.sharding.datasource.username=root",
                        "emall.sharding.datasource.password=" + mysql.getPassword());
        business.run(ctx -> {
            var index = ctx.getBean(ShardRouteIndex.class);
            rows.forEach(row -> index.bindUnique(namespace, Long.toString(row.id()), row.owner()));
            assertThat(redis.delete(rows.stream().map(HistoryRow::cacheKey).toList())).isEqualTo((long) rows.size());
        });
        business.run(ctx -> {
            var index = ctx.getBean(ShardRouteIndex.class);
            var router = ctx.getBean(ShardRoutingOperations.class);
            var db = new JdbcTemplate(ctx.getBean(DataSource.class));
            for (var row : rows) {
                for (int skew : List.of(0, 1, 2)) {
                    if (skew != 0) {
                        redis.opsForValue().set(row.cacheKey(), Long.toString(row.owner() + skew),
                                Duration.ofMinutes(1));
                    }
                    var attempts = new ArrayList<Long>();
                    var result = index.readById(namespace, row.id(), owner -> router.executeRead(table, owner, () -> {
                        attempts.add(owner);
                        return db.queryForList(lookup, Long.class, row.id()).stream().findFirst();
                    }), Long::longValue);
                    assertThat(result).contains(row.owner());
                    if (skew == 0) {
                        assertThat(attempts).containsExactly(row.owner());
                    } else {
                        assertThat(attempts).containsExactly(row.owner() + skew, row.owner());
                    }
                    assertThat(redis.opsForValue().get(row.cacheKey())).isEqualTo(Long.toString(row.owner()));
                    assertThat(redis.getExpire(row.cacheKey(), TimeUnit.SECONDS)).isPositive();
                }
            }
        });
    }

    private record HistoryRow(long id, long owner, String cacheKey) {
    }
}
