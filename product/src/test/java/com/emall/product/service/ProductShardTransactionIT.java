package com.emall.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.cache.ExpiringMapCacheStore;
import com.emall.common.cache.TwoLevelCache;
import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.DefaultShardRoutingOperations;
import com.emall.common.sharding.RoutedDataSource;
import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.product.repository.MybatisPlusOutboxRepository;
import com.emall.product.repository.MybatisPlusProductRepository;
import com.emall.product.repository.ProductMapper;
import com.emall.product.repository.ProductOutboxEventMapper;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ProductShardTransactionIT {
    @TempDir
    static Path evenWork;
    @TempDir
    static Path oddWork;
    @RegisterExtension
    static final MySqlContractDatabase EVEN = new MySqlContractDatabase(() -> evenWork, true);
    @RegisterExtension
    static final MySqlContractDatabase ODD = new MySqlContractDatabase(() -> oddWork, true);
    private final SnowflakeIdGenerator ids = new SnowflakeIdGenerator(1);
    private final TwoLevelCache<Long, ProductCacheEntry> cache = new TwoLevelCache<>(
            new ExpiringMapCacheStore<>(Duration.ofMinutes(1)), new ExpiringMapCacheStore<>(Duration.ofMinutes(1)));

    @Test
    void aFailureAfterAppendingRollsBackTheBusinessRowSequenceAndOutboxWithoutChangingTheDisplayCache()
            throws Exception {
        var even = new JdbcTemplate(EVEN.dataSource());
        var odd = new JdbcTemplate(ODD.dataSource());
        var service = service(event -> {
            assertThat(ShardContext.current().orElseThrow().databaseName()).isEqualTo("catalog_01");
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            throw new IllegalStateException("after product outbox");
        });
        var original = service.get(10001);
        assertThatThrownBy(() -> service.changePrice(10001, new BigDecimal("8.91"))).hasMessage("after product outbox");
        assertThat(ShardContext.current()).isEmpty();
        assertThat(cache.getIfPresent(10001L).orElseThrow().product()).isEqualTo(original);
        assertThat(service.quote(10001, 1).unitPrice()).isEqualByComparingTo("3999.00");
        for (var db : new JdbcTemplate[]{even, odd}) {
            assertThat(count(db, "outbox_event", "aggregate_id", "10001")).isZero();
            assertThat(count(db, "outbox_aggregate_sequence", "aggregate_key", "Product:10001")).isZero();
        }
        var retried = service(event -> assertThat(event.aggregateVersion()).isOne());
        var result = retried.changePrice(10001, new BigDecimal("90071992547409.91"));
        assertThat(cache.getIfPresent(10001L)).isEmpty();
        assertThat(retried.get(10001)).isEqualTo(result);
        assertThat(odd.queryForObject("SELECT price FROM product WHERE sku_id=10001", BigDecimal.class))
                .isEqualByComparingTo("90071992547409.91");
        assertThat(even.queryForObject("SELECT price FROM product WHERE sku_id=10001", BigDecimal.class))
                .isEqualByComparingTo("3999.00");
        assertThat(count(even, "outbox_event", "aggregate_id", "10001")).isZero();
        assertThat(count(odd, "outbox_event", "aggregate_id", "10001")).isOne();
        assertThat(odd.queryForObject("SELECT payload FROM outbox_event WHERE aggregate_id='10001'", String.class))
                .contains("90071992547409.91");
    }

    @Test
    void anEventIdCollisionRollsBackTheProductWithoutLeavingASequenceGap() throws Exception {
        var generator = mock(SnowflakeIdGenerator.class);
        when(generator.nextId()).thenReturn(10006L, 41001L, 41001L, 41002L);
        var versions = new java.util.ArrayList<Long>();
        var service = service(event -> versions.add(event.aggregateVersion()), generator);
        var created = service.create(9006, "before", "digital", new BigDecimal("1.20"));
        assertThatThrownBy(() -> service.rename(created.skuId(), "lost")).hasMessageContaining("event ID");
        assertThat(service.get(created.skuId()).title()).isEqualTo("before");
        assertThat(service.rename(created.skuId(), "after").title()).isEqualTo("after");
        assertThat(versions).containsExactly(1L, 2L);
        var db = new JdbcTemplate(EVEN.dataSource());
        assertThat(db.queryForList(
                "SELECT event_id FROM outbox_event WHERE aggregate_id='10006' " + "ORDER BY aggregate_version",
                String.class)).containsExactly("product-event-41001", "product-event-41002");
        assertThat(db.queryForObject("SELECT title FROM product WHERE sku_id=10006", String.class)).isEqualTo("after");
    }

    @Test
    void competingPriceAndTitleUpdatesAreSerializedOnTheOwningDatabase() throws Exception {
        var even = new JdbcTemplate(EVEN.dataSource());
        var bothReady = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        var first = service(event -> {
        });
        var second = service(event -> {
        });
        try {
            var rename = executor.submit(() -> {
                bothReady.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return first.rename(10002, "revision");
            });
            var price = executor.submit(() -> {
                bothReady.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return second.changePrice(10002, new BigDecimal("7.60"));
            });
            assertThat(bothReady.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(rename.get(10, TimeUnit.SECONDS).title()).isEqualTo("revision");
            assertThat(price.get(10, TimeUnit.SECONDS).price()).isEqualByComparingTo("7.60");
        } finally {
            executor.shutdownNow();
        }
        assertThat(even.queryForObject("SELECT title FROM product WHERE sku_id=10002", String.class))
                .isEqualTo("revision");
        assertThat(even.queryForObject("SELECT price FROM product WHERE sku_id=10002", BigDecimal.class))
                .isEqualByComparingTo("7.60");
        assertThat(even.queryForList(
                "SELECT aggregate_version FROM outbox_event WHERE aggregate_id='10002' " + "ORDER BY aggregate_version",
                Long.class)).containsExactly(1L, 2L);
        assertThat(even.queryForObject(
                "SELECT payload FROM outbox_event WHERE aggregate_id='10002' AND aggregate_version=2", String.class))
                .contains("revision", "7.60");
        assertThat(count(new JdbcTemplate(ODD.dataSource()), "outbox_event", "aggregate_id", "10002")).isZero();
    }

    private int count(JdbcTemplate sql, String table, String column, String key) {
        return sql.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?", Integer.class, key);
    }

    private ProductService service(Consumer<OutboxEvent> afterAppend) throws Exception {
        return service(afterAppend, ids);
    }

    @SuppressWarnings("unchecked")
    private ProductService service(Consumer<OutboxEvent> afterAppend, SnowflakeIdGenerator generator) throws Exception {
        var dataSource = new RoutedDataSource();
        dataSource.setTargetDataSources(Map.of("catalog_00", EVEN.dataSource(), "catalog_01", ODD.dataSource()));
        dataSource.setDefaultTargetDataSource(EVEN.dataSource());
        dataSource.afterPropertiesSet();
        var rules = new ShardRoutingProperties();
        rules.setEnabled(true);
        rules.setDatabasePrefix("catalog");
        rules.setDatabaseShardCount(2);
        var cfg = new MybatisConfiguration();
        cfg.addMapper(ProductMapper.class);
        cfg.addMapper(ProductOutboxEventMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(cfg);
        var session = new SqlSessionTemplate(factory.getObject());
        var products = new MybatisPlusProductRepository(session.getMapper(ProductMapper.class));
        var json = new ObjectMapper().findAndRegisterModules();
        var outbox = new MybatisPlusOutboxRepository(session.getMapper(ProductOutboxEventMapper.class), json) {
            @Override
            public OutboxEvent save(OutboxEvent event) {
                var result = super.save(event);
                afterAppend.accept(result);
                return result;
            }
        };
        ObjectProvider<TwoLevelCache<Long, ProductCacheEntry>> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(cache);
        var service = new ProductService(products, outbox, generator, new DefaultShardRoutingOperations(rules),
                OwnershipGuard.noop(), provider);
        service.configureLocalTransaction(new DataSourceTransactionManager(dataSource), null, 5, "jdbc");
        return service;
    }
}
