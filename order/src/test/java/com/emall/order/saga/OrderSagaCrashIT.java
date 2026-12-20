package com.emall.order.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.trust.ClientTrustContext;
import com.emall.common.trust.RiskGuard;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.order.CommitCrash;
import com.emall.order.domain.OrderClientContext;
import com.emall.order.integration.InventoryClient;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.order.repository.MybatisPlusOrderRepository;
import com.emall.order.repository.MybatisPlusOutboxRepository;
import com.emall.order.repository.OrderMapper;
import com.emall.order.repository.OrderOutboxEventMapper;
import com.emall.order.repository.OrderRouteMapper;
import com.emall.order.transaction.OrderLocalTransaction;
import com.emall.order.workflow.OrderCreateWorkflow;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.emall.testsupport.RedisContractCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

@EnabledIfSystemProperty(named = "emall.inventory.rpc-jar", matches = ".+")
class OrderSagaCrashIT {
    @TempDir
    static Path work;
    @TempDir
    static Path stockWork;
    @TempDir
    static Path cacheWork;
    @RegisterExtension
    static final MySqlContractDatabase ORDERS = new MySqlContractDatabase(() -> work, true);
    @RegisterExtension
    static final MySqlContractDatabase STOCK = new MySqlContractDatabase(() -> stockWork, false);
    @RegisterExtension
    static final RedisContractCache CACHE = new RedisContractCache(() -> cacheWork);

    @Test
    void recoveryReleasesOnlyUncommittedSplitHoldsAfterTheOrderProcessDies() throws Exception {
        var jar = Path.of(System.getProperty("emall.inventory.rpc-jar"));
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var node = new PackagedTradeService(jar, "saga-stock", stockWork, STOCK.dataSource(), broker, CACHE,
                    "--spring.flyway.enabled=true", "--emall.id.worker-id=83")) {
                node.awaitReady(HttpClient.newHttpClient());
                interruptCheckout(node.address(), false, 90101);
                interruptCheckout(node.address(), true, 90102);
            }
        });
    }

    private void interruptCheckout(String address, boolean committed, long sku) throws Exception {
        String key = "checkout-" + sku;
        var client = RestClient.create(address);
        client.post().uri("/api/inventory/{sku}/stock", sku).header("Idempotency-Key", "seed-" + sku)
                .body(Map.of("requestId", "seed-" + sku, "quantity", 10)).retrieve().toBodilessEntity();
        client.post().uri("/api/inventory/{sku}/buckets", sku).body(Map.of("bucketCount", 2)).retrieve()
                .toBodilessEntity();
        var dir = Files.createDirectory(work.resolve(key));
        CommitCrash.interrupt(Writer.class, ORDERS.dataSource(), dir, committed, address, key, Long.toString(sku));

        var replacement = new Checkout(ORDERS.dataSource(), address);
        var saga = replacement.state.require(key);
        assertThat(saga.quantity()).isEqualTo(6);
        assertThat(saga.status()).isEqualTo(OrderSagaStatus.RUNNING);
        assertThat(saga.stage())
                .isEqualTo(committed ? OrderSagaStage.ORDER_PERSISTED : OrderSagaStage.INVENTORY_RESERVED);
        var db = new JdbcTemplate(ORDERS.dataSource());
        for (String table : List.of("order_record", "order_route_index")) {
            assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE request_id=?", Long.class, key))
                    .as(table).isEqualTo(committed ? 1L : 0L);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?", Long.class,
                Long.toString(saga.orderId()))).isEqualTo(committed ? 1L : 0L);
        var stock = new JdbcTemplate(STOCK.dataSource());
        String held = "SELECT reserved FROM inventory_bucket WHERE sku_id=? ORDER BY bucket_no";
        assertThat(stock.queryForList(held, Long.class, sku)).containsExactlyInAnyOrder(5L, 1L);
        replacement.coordinator.recover(saga);
        var resolved = replacement.state.require(key);
        assertThat(resolved.status()).isEqualTo(committed ? OrderSagaStatus.COMPLETED : OrderSagaStatus.COMPENSATED);
        replacement.coordinator.recover(saga);
        replacement.coordinator.recover(resolved);
        assertThat(replacement.state.require(key)).isEqualTo(resolved);
        assertThat(stock.queryForList(held, Long.class, sku)).containsExactlyInAnyOrder(committed ? 5L : 0L,
                committed ? 1L : 0L);
        assertThat(
                stock.queryForObject("SELECT status FROM inventory_reservation WHERE request_id=?", String.class, key))
                .isEqualTo(committed ? "RESERVED" : "RELEASED");
        assertThat(stock.queryForObject(
                "SELECT COUNT(*) FROM inventory_stock_ledger WHERE request_id=?" + " AND operation='STOCK_RELEASED'",
                Long.class, key)).isEqualTo(committed ? 0L : 2L);
        assertThat(stock.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?", Long.class, key))
                .isEqualTo(committed ? 1L : 2L);
    }

    static final class Writer {
        public static void main(String[] args) throws Exception {
            var checkout = new Checkout(CommitCrash.database(), args[2]);
            var outbox = new MybatisPlusOutboxRepository(checkout.session.getMapper(OrderOutboxEventMapper.class),
                    new ObjectMapper().findAndRegisterModules()) {
                @Override
                public OutboxEvent save(OutboxEvent event) {
                    var saved = super.save(event);
                    CommitCrash.pause(Path.of(args[0]), Boolean.parseBoolean(args[1]));
                    return saved;
                }
            };
            var quotes = new ProductQuoteClient(null) {
                @Override
                public PriceQuoteView quote(long sku, int quantity) {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return new PriceQuoteView(sku, BigDecimal.ONE, quantity, BigDecimal.valueOf(quantity), "CNY", 1,
                            Instant.now());
                }
            };
            var workflow = new OrderCreateWorkflow(checkout.orders, outbox, new SnowflakeIdGenerator(21),
                    checkout.inventory, quotes, BusinessMetrics.noop(), RiskGuard.noop(), checkout.coordinator,
                    checkout.transaction);
            workflow.create(args[3], 31, Long.parseLong(args[4]), 6, OrderClientContext.webDefault(),
                    ClientTrustContext.anonymous());
            throw new AssertionError("Checkout returned without a process crash");
        }
    }

    private static final class Checkout {
        private final SqlSessionTemplate session;
        private final MybatisPlusOrderRepository orders;
        private final OrderSagaStateService state;
        private final InventoryClient inventory;
        private final OrderSagaCoordinator coordinator;
        private final OrderLocalTransaction transaction;

        Checkout(DataSource db, String address) throws Exception {
            var config = new MybatisConfiguration();
            config.addMapper(OrderMapper.class);
            config.addMapper(OrderRouteMapper.class);
            config.addMapper(OrderSagaMapper.class);
            config.addMapper(OrderOutboxEventMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setConfiguration(config);
            factory.setDataSource(db);
            session = new SqlSessionTemplate(factory.getObject());
            orders = new MybatisPlusOrderRepository(session.getMapper(OrderMapper.class),
                    session.getMapper(OrderRouteMapper.class));
            state = new OrderSagaStateService(
                    new MybatisPlusOrderSagaRepository(session.getMapper(OrderSagaMapper.class)));
            var http = RestClient.builder().baseUrl(address).requestInterceptor((request, body, next) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(TransactionSynchronizationManager.hasResource(db)).isFalse();
                return next.execute(request, body);
            }).build();
            inventory = new InventoryClient(http, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()));
            coordinator = new OrderSagaCoordinator(state, orders, inventory, ShardRoutingOperations.noop());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("transactionManager", new DataSourceTransactionManager(db));
            transaction = new OrderLocalTransaction(beans.getBeanProvider(PlatformTransactionManager.class),
                    beans.getBeanProvider(MeterRegistry.class), 3);
        }
    }
}
