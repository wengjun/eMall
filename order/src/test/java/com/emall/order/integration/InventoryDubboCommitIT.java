package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.api.ErrorCode;
import com.emall.common.event.EventTypes;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.web.OutboundDeadline;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.order.domain.OrderStatus;
import com.emall.order.repository.InMemoryOrderRepository;
import com.emall.order.repository.InMemoryOutboxRepository;
import com.emall.order.service.OrderService;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.emall.testsupport.RedisContractCache;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

@EnabledIfSystemProperty(named = "emall.inventory.rpc-jar", matches = ".+")
class InventoryDubboCommitIT {
    private static final long SKU = 10001;
    @TempDir
    static Path work;
    @TempDir
    static Path cacheWork;
    @RegisterExtension
    static final MySqlContractDatabase STOCK = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final RedisContractCache CACHE = new RedisContractCache(() -> cacheWork);

    @Test
    void providerCanCommitAfterClientTimeoutWithoutDoubleSellingOnRetry() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var jar = Path.of(System.getProperty("emall.inventory.rpc-jar"));
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var node = new PackagedTradeService(jar, "stock-rpc", work, STOCK.dataSource(), broker, CACHE,
                    "--spring.flyway.enabled=true", "--emall.id.worker-id=82", "--dubbo.enabled=true",
                    "--emall.rpc.protocol=dubbo", "--dubbo.protocol.host=127.0.0.1", "--dubbo.protocol.port=" + port)) {
                node.awaitReady(HttpClient.newHttpClient());
                var app = new ApplicationConfig("order-commit-it");
                app.setQosEnable(false);
                var ref = new ReferenceConfig<InventoryRpcService>();
                ref.setInterface(InventoryRpcService.class);
                ref.setScope("remote");
                ref.setUrl("tri://127.0.0.1:" + port);
                ref.setRetries(0);
                ref.setTimeout(12000);
                var bootstrap = DubboBootstrap.newInstance();
                try {
                    bootstrap.application(app).registry(new RegistryConfig("N/A")).reference(ref).start();
                    var remote = ref.get();
                    checkGuards(node.address(), remote);
                    var client = new InventoryClient(null,
                            new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()), "dubbo");
                    ReflectionTestUtils.setField(client, "inventoryRpcService", remote);
                    checkRecovery(client);
                } finally {
                    bootstrap.destroy();
                }
            }
        });
    }

    private void checkGuards(String address, InventoryRpcService remote) {
        var http = new InventoryClient(org.springframework.web.client.RestClient.create(address),
                new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()));
        var sql = new JdbcTemplate(STOCK.dataSource());
        String id = "rpc-warmup";
        assertThat(remote.reserve(new com.emall.common.rpc.ReserveInventoryCommand(id, SKU, 1)).status())
                .isEqualTo("RESERVED");
        assertThat(remote.confirmMatching(id, SKU, 2).error()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(remote.cancelMatching(id, SKU, 2).error()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(http.confirm(id, SKU, 2).reason()).isEqualTo("CONFLICT");
        assertThat(http.cancelReservation(id, SKU, 2)).isNull();
        assertThat(remote.getReservation(id).status()).isEqualTo("RESERVED");
        assertThat(
                sql.queryForList("SELECT operation FROM inventory_stock_ledger WHERE request_id=?", String.class, id))
                .containsExactly("STOCK_RESERVED");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?", Long.class, id))
                .isOne();
        assertThat(http.cancelReservation(id, SKU, 1).released()).isTrue();
        assertThat(remote.cancelMatching(id, SKU, 1).reservation().status()).isEqualTo("RELEASED");
        assertThat(remote.confirmMatching(id, SKU, 1).reservation().status()).isEqualTo("RELEASED");
        assertThat(http.confirm(id, SKU, 1).released()).isTrue();
        assertThat(
                sql.queryForList("SELECT operation FROM inventory_stock_ledger WHERE request_id=?", String.class, id))
                .containsExactlyInAnyOrder("STOCK_RESERVED", "STOCK_RELEASED");
    }

    private void checkRecovery(InventoryClient client) throws Exception {
        var quotes = mock(ProductQuoteClient.class);
        when(quotes.quote(SKU, 3))
                .thenReturn(new PriceQuoteView(SKU, BigDecimal.ONE, 3, BigDecimal.valueOf(3), "CNY", 1, Instant.now()));
        var events = new InMemoryOutboxRepository();
        var orders =
                new OrderService(new InMemoryOrderRepository(), events, new SnowflakeIdGenerator(81), client, quotes);
        var order = orders.create("rpc-lost", 51, SKU, 3);
        assertThat(order.status()).isEqualTo(OrderStatus.CREATED);
        assertCachedOwner("rpc-lost");
        var sql = new JdbcTemplate(STOCK.dataSource());
        // Delay the actual UPDATE until the consumer has exhausted its RPC deadline.
        try (var lock = STOCK.dataSource().getConnection(); var statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            try (var row = statement.executeQuery("SELECT reserved FROM inventory_item WHERE sku_id=10001 FOR UPDATE");
                    var deadline = OutboundDeadline.start(Duration.ofMillis(1200))) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(3);
                assertThatThrownBy(() -> orders.pay(order.orderId())).isInstanceOf(RpcException.class)
                        .matches(InventoryDubboCommitIT::hasRpcTimeout, "a Dubbo timeout in the cause chain");
                assertThat(orders.get(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
                assertThat(status(sql)).as("the locked update has not committed").isEqualTo("RESERVED");
            } finally {
                lock.rollback();
            }
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!"CONFIRMED".equals(status(sql)) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(status(sql)).as("the original call committed before retry").isEqualTo("CONFIRMED");
        assertThat(orders.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(orders.pay(order.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(sql.queryForObject("SELECT reserved FROM inventory_item WHERE sku_id=10001", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT sold FROM inventory_item WHERE sku_id=10001", Long.class)).isEqualTo(3);
        assertThat(sql.queryForList("SELECT operation FROM inventory_stock_ledger WHERE request_id='rpc-lost'",
                String.class)).containsExactlyInAnyOrder("STOCK_RESERVED", "STOCK_CONFIRMED");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id='rpc-lost'", Long.class))
                .isEqualTo(2);
        for (String type : java.util.List.of(EventTypes.ORDER_CREATED, EventTypes.ORDER_PAID)) {
            var claimed = events.claimPublishable("rpc-it", Instant.now(), Duration.ofSeconds(15), 5);
            assertThat(claimed).hasSize(1);
            var event = claimed.get(0);
            assertThat(event.eventType()).isEqualTo(type);
            assertThat(events.finishClaim("rpc-it", event.published())).isTrue();
        }
        assertThat(events.findPublishable(Instant.now(), 5)).isEmpty();
    }

    private static boolean hasRpcTimeout(Throwable failure) {
        // AsyncRpcResult may wrap the original Triple timeout in an unclassified
        // RpcException.
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof RpcException rpc && rpc.isTimeout()) {
                return true;
            }
        }
        return false;
    }

    private void assertCachedOwner(String requestId) {
        var settings = new RedisStandaloneConfiguration(CACHE.host(), CACHE.port());
        settings.setPassword(CACHE.password());
        var factory = new LettuceConnectionFactory(settings);
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var key = "emall:shard-route:inventory-reservation:" + ShardRouteIndex.lookupHash(requestId);
            assertThat(redis.opsForValue().get(key)).isEqualTo(Long.toString(SKU));
            assertThat(redis.getExpire(key)).isPositive();
        } finally {
            factory.destroy();
        }
    }

    private String status(JdbcTemplate sql) {
        return sql.queryForObject("SELECT status FROM inventory_reservation WHERE request_id='rpc-lost'", String.class);
    }
}
