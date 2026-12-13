package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.MybatisPlusAggregateVersionGuard;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OrderEventPayload;
import com.emall.inventory.messaging.OrderFailureEventConsumer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.inventory.job.ReservationExpirationJob;
import com.emall.inventory.repository.InventoryRepository.Expiration;
import com.emall.inventory.repository.InventoryBucketMapper;
import com.emall.inventory.repository.InventoryItemMapper;
import com.emall.inventory.repository.InventoryReservationMapper;
import com.emall.inventory.repository.InventoryStockLedgerMapper;
import com.emall.inventory.repository.MybatisPlusInventoryRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

abstract class InventoryRouteTransactionContract {
    abstract DataSource database() throws Exception;

    String nonUtcSession() {
        return "SET time_zone = '+08:00'";
    }

    @Test
    void stalledDirectoryLeavesTheOnlyBusinessConnectionFreeAndRollbackDoesNotReleaseTheOwner() throws Exception {
        var config = new HikariConfig();
        config.setDataSource(database());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1500);
        try (var pool = new HikariDataSource(config)) {
            var sql = new JdbcTemplate(pool);
            var index = spy(ShardRouteIndex.local());
            var outbox = mock(OutboxRepository.class);
            var first = service(pool, index, outbox);
            first.addStock("seed", 41, 5);
            String key = "reservation-owner";
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                entered.countDown();
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                return call.callRealMethod();
            }).when(index).claimRetainedOwner("inventory-reservation", key, 41L);
            doAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                throw new IllegalStateException("outbox unavailable");
            }).when(outbox).save(any());
            var worker = Executors.newSingleThreadExecutor();
            try {
                var result = worker.submit(() -> first.reserve(key, 41, 2));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(sql.queryForObject("SELECT reserved FROM inventory_item WHERE sku_id=41", Long.class))
                        .isZero();
                release.countDown();
                assertThatThrownBy(() -> result.get(10, TimeUnit.SECONDS)).hasRootCauseMessage("outbox unavailable");
            } finally {
                release.countDown();
                worker.shutdownNow();
            }
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE request_id=?", Long.class,
                    key)).isZero();
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM inventory_stock_ledger WHERE request_id=?", Long.class,
                    key)).isZero();
            assertThat(sql.queryForObject("SELECT reserved FROM inventory_item WHERE sku_id=41", Long.class)).isZero();
            var restarted = service(pool, index, mock(OutboxRepository.class));
            assertThatThrownBy(() -> restarted.reserve(key, 42, 2))
                    .isInstanceOf(com.emall.common.exception.BusinessException.class);
            doAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return call.callRealMethod();
            }).when(index).authoritativeOwner("inventory-reservation", key);
            org.mockito.Mockito.doReturn(java.util.OptionalLong.of(999L)).when(index).resolve("inventory-reservation",
                    key);
            restarted.reserve(key, 41, 2);
            restarted.reserve(key, 41, 2);
            restarted.release(key);
            restarted.release(key);
            assertThat(restarted.get(41).available()).isEqualTo(5);
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM inventory_stock_ledger WHERE request_id=?", Long.class,
                    key)).isEqualTo(2L);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
            tx.executeWithoutResult(status -> assertThatThrownBy(() -> restarted.confirm(key))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("precede"));
        }
    }

    @Test
    void failedInboxCommitRollsBackReleaseAndRedeliveryUsesTheSameVerifiedSku() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var json = new ObjectMapper().findAndRegisterModules();
        var index = spy(ShardRouteIndex.local());
        var service = service(db, index, mock(OutboxRepository.class));
        String key = "message-reservation";
        service.addStock("message-seed", 71, 10);
        service.reserve(key, 71, 3);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.callRealMethod();
        }).when(index).authoritativeOwner("inventory-reservation", key);
        org.mockito.Mockito.doReturn(java.util.OptionalLong.of(999L)).when(index).resolve("inventory-reservation", key);
        var session = session(db);
        var inbox = spy(new MybatisPlusProcessedMessageRepositorySupport(
                session.getMapper(ProcessedMessageRecordMapper.class)) {
        });
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            call.callRealMethod();
            if (fail.getAndSet(false)) {
                throw new IllegalStateException("receipt failure");
            }
            return null;
        }).when(inbox).markProcessed(org.mockito.ArgumentMatchers.anyString());
        var consumer = new OrderFailureEventConsumer(json, service, BusinessMetrics.noop(), inbox, 3,
                new DataSourceTransactionManager(db), ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                new MybatisPlusAggregateVersionGuard(session.getMapper(AggregateVersionRecordMapper.class)));
        var event = OutboxEvent
                .create("inventory-release-71", "Order", "901", EventTypes.ORDER_CANCELLED, "order", "1",
                        new OrderEventPayload(901, 81, 71, 3, "WEB", "test", "test", BigDecimal.ONE, BigDecimal.TEN,
                                BigDecimal.ZERO, BigDecimal.TEN, "CNY", 1, "", key, "CANCELLED"))
                .withAggregateVersion(1);
        String message = json.writeValueAsString(event);
        assertThatThrownBy(() -> consumer.onOrderEvent(message)).hasMessageContaining("receipt failure");
        assertThat(service.get(71).reserved()).isEqualTo(3);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM consumed_aggregate_version WHERE aggregate_id='901'",
                Long.class)).isZero();
        consumer.onOrderEvent(message);
        consumer.onOrderEvent(message);
        assertThat(service.get(71).available()).isEqualTo(10);
        assertThat(sql.queryForObject(
                "SELECT COUNT(*) FROM inventory_stock_ledger WHERE request_id=? AND operation='STOCK_RELEASED'",
                Long.class, key)).isOne();
        assertThat(sql.queryForObject("SELECT status FROM processed_message WHERE message_id=?", String.class,
                event.eventId())).isEqualTo("PROCESSED");
    }

    @Test
    void delayedUnsequencedCancellationCannotReleaseAReservationAfterVersionedCutover() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var json = new ObjectMapper().findAndRegisterModules();
        var service = service(db, ShardRouteIndex.local(), mock(OutboxRepository.class));
        var session = session(db);
        var inbox = new MybatisPlusProcessedMessageRepositorySupport(
                session.getMapper(ProcessedMessageRecordMapper.class)) {
        };
        var listener = new OrderFailureEventConsumer(json, service, BusinessMetrics.noop(), inbox, 3,
                new DataSourceTransactionManager(db), ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                new MybatisPlusAggregateVersionGuard(session.getMapper(AggregateVersionRecordMapper.class)));
        service.addStock("migration-seed", 972, 10);
        for (String key : java.util.List.of("before", "cutover", "delayed")) {
            service.reserve(key, 972, 2);
        }
        String before = cancellation(json, "before", true);
        listener.onOrderEvent(before);
        assertThat(service.get(972).reserved()).isEqualTo(4);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM consumed_aggregate_version WHERE aggregate_id='9721'",
                Long.class)).as("No zero baseline visible to an older consumer").isZero();
        listener.onOrderEvent(cancellation(json, "cutover", false));
        listener.onOrderEvent(before);
        assertThatThrownBy(() -> listener.onOrderEvent(cancellation(json, "delayed", true)))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        assertThat(service.get(972).reserved()).isEqualTo(2);
        assertThat(sql.queryForObject(
                "SELECT aggregate_version FROM consumed_aggregate_version WHERE aggregate_id='9721'", Long.class))
                .isEqualTo(8);
        assertThat(sql.queryForObject("SELECT status FROM processed_message WHERE message_id='cancel-delayed'",
                String.class)).isEqualTo("FAILED");
        assertThat(sql.queryForObject("""
                SELECT COUNT(*) FROM inventory_stock_ledger WHERE request_id='delayed' AND operation='STOCK_RELEASED'
                """, Long.class)).isZero();
    }

    private String cancellation(ObjectMapper json, String key, boolean legacy) throws Exception {
        var payload = new OrderEventPayload(9721, 81, 972, 2, "WEB", "test", "test", BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.TEN, "CNY", 1, "", key, "CANCELLED");
        var event =
                OutboxEvent.create("cancel-" + key, "Order", "9721", EventTypes.ORDER_CANCELLED, "order", "1", payload)
                        .withAggregateVersion(8);
        com.fasterxml.jackson.databind.node.ObjectNode wire = json.valueToTree(event);
        if (legacy) {
            wire.remove(java.util.List.of("schemaVersion", "aggregateVersion", "producer", "producerVersion",
                    "occurredAt"));
        }
        return json.writeValueAsString(wire);
    }

    @Test
    void expiredWorkSurvivesRestartAndDirectoryFailureWithoutStarvingLaterHolds() throws Exception {
        var config = new HikariConfig();
        config.setDataSource(database());
        config.setMaximumPoolSize(4);
        config.setConnectionInitSql(nonUtcSession());
        try (var db = new HikariDataSource(config)) {
            exerciseExpiration(db);
        }
    }

    private void exerciseExpiration(DataSource db) throws Exception {
        var sql = new JdbcTemplate(db);
        var index = spy(ShardRouteIndex.local());
        var outbox = mock(OutboxRepository.class);
        var first = service(db, index, outbox);
        long sku = 811;
        first.addStock("expiry-seed", sku, 10);
        for (String id : java.util.List.of("expiry-a", "expiry-b", "expiry-c", "expiry-live")) {
            first.reserve(id, sku, 1);
        }
        sql.update("UPDATE inventory_reservation SET expires_at='2020-01-01' WHERE request_id IN (?,?,?)", "expiry-a",
                "expiry-b", "expiry-c");
        var routesHealthy = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            if (!routesHealthy.get()) {
                throw new IllegalStateException("directory unavailable");
            }
            return call.callRealMethod();
        }).when(index).authoritativeOwner("inventory-reservation", "expiry-a");
        var held = new Expiration("expiry-a", sku);
        var repo = repository(db);
        var other = repository(db);
        var abandoned = new Expiration("expiry-b", sku);
        Runnable valid = () -> {
        };
        assertThat(first.releaseExpired(abandoned, valid)).isFalse();
        assertThat(first.releaseExpired(new Expiration("expiry-live", sku), valid)).isFalse();
        assertThat(repo.claimExpiration(new Expiration("expiry-live", sku))).isFalse();
        assertThat(repo.claimExpiration(new Expiration("expiry-b", sku + 1))).isFalse();
        var gate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> {
                gate.await();
                return repo.claimExpiration(abandoned);
            });
            var right = pool.submit(() -> {
                gate.await();
                return other.claimExpiration(abandoned);
            });
            gate.countDown();
            assertThat(left.get(10, TimeUnit.SECONDS)).isNotEqualTo(right.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        var lostDuringLookup = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            lostDuringLookup.set(true);
            return call.callRealMethod();
        }).when(index).authoritativeOwner("inventory-reservation", abandoned.requestId());
        assertThatThrownBy(() -> first.releaseExpired(abandoned, () -> {
            if (lostDuringLookup.get()) {
                throw new IllegalStateException("lease lost during directory lookup");
            }
        })).hasMessageContaining("lease lost during directory lookup");
        assertThat(first.get(sku).reserved()).isEqualTo(4);
        try (var coordinator = new PartitionedShardWorkCoordinator(ShardRoutingOperations.noop(),
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "expiration-test"))) {
            var job = new ReservationExpirationJob(repo, first, coordinator, 1, Duration.ofSeconds(30));
            assertThat(job.releaseExpiredReservations(1)).isZero();
            var restarted = service(db, index, outbox);
            sql.update("UPDATE inventory_reservation SET expiration_retry_at='2020-01-02' WHERE request_id=?",
                    held.requestId());
            assertThat(repository(db).dueExpirations(1)).containsExactly(new Expiration("expiry-c", sku));
            var resumed =
                    new ReservationExpirationJob(repository(db), restarted, coordinator, 1, Duration.ofSeconds(30));
            assertThat(resumed.releaseExpiredReservations(1)).isOne();
            assertThat(resumed.releaseExpiredReservations(1)).isZero();
            assertThat(repository(db).dueExpirations(1)).isEmpty();
            assertThat(first.get(sku).reserved()).isEqualTo(3);
            assertThatThrownBy(() -> restarted.releaseExpired(new Expiration(held.requestId(), sku + 1), valid))
                    .hasMessageContaining("directory unavailable");
            routesHealthy.set(true);
            assertThatThrownBy(() -> restarted.releaseExpired(new Expiration(held.requestId(), sku + 1), valid))
                    .hasMessageContaining("does not match");
            sql.update("UPDATE inventory_reservation SET expiration_retry_at='2020-01-02' WHERE request_id IN (?,?)",
                    held.requestId(), abandoned.requestId());
            assertThat(resumed.releaseExpiredReservations(2)).isEqualTo(2);
            assertThat(resumed.releaseExpiredReservations(2)).isZero();
            assertThat(repo.claimExpiration(held)).isFalse();
            assertThat(first.get(sku).reserved()).isOne();
            assertThat(sql.queryForList(
                    "SELECT request_id FROM inventory_stock_ledger WHERE sku_id=? " + "AND operation='STOCK_RELEASED'",
                    String.class, sku)).containsExactlyInAnyOrder("expiry-a", "expiry-b", "expiry-c");
        }
    }

    final SqlSessionTemplate session(DataSource db) throws Exception {
        var cfg = new MybatisConfiguration();
        cfg.addMapper(InventoryItemMapper.class);
        cfg.addMapper(InventoryBucketMapper.class);
        cfg.addMapper(InventoryReservationMapper.class);
        cfg.addMapper(InventoryStockLedgerMapper.class);
        cfg.addMapper(ProcessedMessageRecordMapper.class);
        cfg.addMapper(AggregateVersionRecordMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(cfg);
        factory.setDataSource(db);
        return new SqlSessionTemplate(factory.getObject());
    }

    private MybatisPlusInventoryRepository repository(DataSource db) throws Exception {
        var sql = session(db);
        return new MybatisPlusInventoryRepository(sql.getMapper(InventoryItemMapper.class),
                sql.getMapper(InventoryBucketMapper.class), sql.getMapper(InventoryReservationMapper.class),
                sql.getMapper(InventoryStockLedgerMapper.class));
    }

    private InventoryService service(DataSource db, ShardRouteIndex index, OutboxRepository outbox) throws Exception {
        var service = new InventoryService(repository(db), outbox, new SnowflakeIdGenerator(1),
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), BusinessMetrics.noop(),
                new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(), Duration.ofSeconds(30),
                        Duration.ofDays(1)),
                index);
        service.configureLocalTransaction(new DataSourceTransactionManager(db), null, 5, "jdbc");
        return service;
    }
}
