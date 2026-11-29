package com.emall.inventory.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.emall.common.event.EventTypes;
import com.emall.common.event.InventoryReservationEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.idempotency.IdempotencyAutoConfiguration;
import com.emall.common.idempotency.IdempotencyKey;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.IdempotencyStartStatus;
import com.emall.common.messaging.AggregateVersionGuard;
import com.emall.common.messaging.EventVersionGapException;
import com.emall.common.outbox.OutboxRepository;
import com.emall.inventory.domain.InventoryBucket;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryLedgerOperation;
import com.emall.inventory.domain.InventoryMode;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.domain.InventoryStockLedger;
import com.emall.inventory.domain.InventoryStockSummary;
import com.emall.inventory.domain.ReservationStatus;
import com.emall.inventory.service.InventoryCutoverContract;
import com.emall.inventory.service.InventoryService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.dao.DuplicateKeyException;

@SpringBootTest(properties = {"emall.storage=jdbc", "spring.flyway.enabled=true",
        "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.enabled=false",
        "spring.kafka.listener.auto-startup=false", "dubbo.application.qos-enable=false"})
@org.springframework.context.annotation.Import(LegacyInventoryFixture.class)
abstract class InventoryDatabaseContract {

    @SpyBean
    private InventoryRepository inventoryRepository;

    @Autowired
    private InventoryService inventoryService;
    @Autowired
    private JdbcTemplate db;
    @Autowired
    private InventoryReadCheckpoint checkpoint;

    @Test
    void stockRequestAndResultSurviveAnIndependentApplicationContext() {
        long sku = 9821;
        String request = "restock-from-second-instance";
        var key = IdempotencyKey.of("inventory-stock", String.valueOf(sku), request, "add");
        assertThat(inventoryService.addStock(request, sku, 7).total()).isEqualTo(7);
        assertThat(db.queryForList("SELECT status FROM idempotency_record WHERE idempotency_key=?", String.class,
                key.storageKey())).containsExactly("SUCCEEDED");
        new ApplicationContextRunner().withBean(DataSource.class, () -> new DelegatingDataSource(db.getDataSource()))
                .withConfiguration(
                        AutoConfigurations.of(MybatisPlusAutoConfiguration.class, IdempotencyAutoConfiguration.class))
                .withPropertyValues("emall.storage=jdbc").run(second -> {
                    var service = second.getBean(IdempotencyService.class);
                    String digest = service.digest("skuId=" + sku + ",quantity=7");
                    var replay = service.begin(key, "InventoryStock", String.valueOf(sku), digest);
                    assertThat(replay.status()).isEqualTo(IdempotencyStartStatus.REPLAY_SUCCEEDED);
                    assertThat(replay.record().responseDigest()).isEqualTo(service.digest("skuId=" + sku + ",total=7"));
                    assertThatThrownBy(() -> service.begin(key, "InventoryStock", String.valueOf(sku),
                            service.digest("skuId=" + sku + ",quantity=8")))
                            .isInstanceOfSatisfying(BusinessException.class,
                                    error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.CONFLICT));
                });
        assertThat(inventoryService.addStock(request, sku, 7).total()).isEqualTo(7);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id=?", Long.class, sku))
                .isOne();
    }

    @Test
    void abortingACompletedRestockRollsBackTheReplayResultWithTheStock() {
        long sku = 9822;
        String request = "aborted-restock";
        String key = IdempotencyKey.of("inventory-stock", String.valueOf(sku), request, "add").storageKey();
        doAnswer(call -> {
            var result = call.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    assertThat(db.queryForObject("SELECT status FROM idempotency_record WHERE idempotency_key=?",
                            String.class, key)).isEqualTo("SUCCEEDED");
                    throw new IllegalStateException("abort before restock commit");
                }
            });
            return result;
        }).doCallRealMethod().when(inventoryRepository).addItemStock(sku, 5, InventoryMode.SINGLE_ROW);
        assertThatThrownBy(() -> inventoryService.addStock(request, sku, 5)).hasMessage("abort before restock commit");
        assertThat(db.queryForList("SELECT status FROM idempotency_record WHERE idempotency_key=?", key)).isEmpty();
        assertThat(inventoryRepository.findItem(sku)).isEmpty();
        assertThat(inventoryRepository.findStockLedger(sku, 1)).isEmpty();
        assertThat(inventoryService.addStock(request, sku, 5).total()).isEqualTo(5);
        assertThat(inventoryService.addStock(request, sku, 5).total()).isEqualTo(5);
        assertThat(inventoryRepository.findStockLedger(sku, 2)).hasSize(1);
    }

    @Test
    void stockQueryDoesNotCombineOldBaseCountersWithNewBucketCounters() throws Exception {
        executor = Executors.newSingleThreadExecutor();
        verifySnapshot(9804, true);
        verifySnapshot(9805, false);
    }

    private void verifySnapshot(long sku, boolean splitRead) throws Exception {
        inventoryService.addStock("snapshot-seed", sku, 16);
        inventoryService.reserve("snapshot-base-" + sku, sku, 4);
        inventoryService.initializeBuckets(sku, 2);
        assertThat(inventoryService.reserve("snapshot-bucket-" + sku, sku, 3).bucketNo()).isNotNull();
        var sampled = new CountDownLatch(1);
        var writer = executor.submit(() -> {
            assertThat(sampled.await(10, TimeUnit.SECONDS)).isTrue();
            inventoryService.release("snapshot-base-" + sku);
            inventoryService.confirm("snapshot-bucket-" + sku);
            return null;
        });
        checkpoint.afterFirstItemRead.set(() -> {
            sampled.countDown();
            writer.get(10, TimeUnit.SECONDS);
            return null;
        });
        try {
            var before = splitRead
                    ? inventoryRepository.findItem(sku).orElseThrow()
                            .aggregate(inventoryRepository.summarizeBuckets(sku))
                    : inventoryService.get(sku);
            assertThat(sampled.getCount()).isZero();
            assertThat(List.of(before.reserved(), before.sold()))
                    .isEqualTo(splitRead ? List.of(4L, 3L) : List.of(7L, 0L));
        } finally {
            checkpoint.afterFirstItemRead.remove();
            sampled.countDown();
        }
        var after = inventoryService.get(sku);
        assertThat(List.of(after.reserved(), after.sold())).containsExactly(0L, 3L);
    }

    @Test
    void concurrentCutoverAndRestocksReconcileWithReplayedReservations() throws Exception {
        long sku = 9801;
        inventoryService.addStock("mix-seed", sku, 60);
        inventoryService.reserve("mix-legacy-sale", sku, 5);
        inventoryService.reserve("mix-legacy-return", sku, 7);
        executor = Executors.newFixedThreadPool(6);
        List<Runnable> writers = new ArrayList<>();
        for (int worker = 0; worker < 5; worker++) {
            int id = worker;
            writers.add(() -> {
                for (int i = 0; i < 4; i++) {
                    String key = "mix-restock-" + id + "-" + i;
                    inventoryService.addStock(key, sku, 3);
                    inventoryService.addStock(key, sku, 3);
                }
            });
        }
        writers.add(() -> {
            inventoryService.initializeBuckets(sku, 2);
            inventoryService.initializeBuckets(sku, 8);
        });
        race(writers);
        assertThat(inventoryService.buckets(sku)).hasSize(8);
        List<Runnable> reservations = new ArrayList<>();
        for (int worker = 0; worker < 6; worker++) {
            int id = worker;
            reservations.add(() -> {
                String key = "mix-reserve-" + id;
                var held = inventoryService.reserve(key, sku, 2);
                assertThat(held.status()).isEqualTo(ReservationStatus.RESERVED);
                assertThat(held.bucketNo()).isNotNull();
                assertThat(inventoryService.reserve(key, sku, 2).bucketNo()).isEqualTo(held.bucketNo());
                if (id % 3 == 0) {
                    inventoryService.confirm(key);
                    inventoryService.confirm(key);
                } else if (id % 3 == 1) {
                    inventoryService.release(key);
                    inventoryService.release(key);
                }
            });
        }
        race(reservations);
        inventoryService.release("mix-legacy-return");
        inventoryService.release("mix-legacy-return");
        inventoryService.confirm("mix-legacy-sale");
        inventoryService.confirm("mix-legacy-sale");
        var item = inventoryService.get(sku);
        assertThat(List.of(item.total(), item.reserved(), item.sold(), item.available())).containsExactly(120L, 4L, 9L,
                107L);
        assertThat(db.queryForObject(
                "SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id=? " + "AND operation='STOCK_ADDED'",
                Long.class, sku)).isEqualTo(21L);
        assertThat(db.queryForObject(
                "SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id=? " + "AND operation='BUCKETS_ACTIVATED'",
                Long.class, sku)).isOne();
        for (String field : List.of("total", "reserved", "sold")) {
            long physical = db.queryForObject("SELECT i." + field + "+(SELECT SUM(b." + field
                    + ") FROM inventory_bucket b WHERE b.sku_id=i.sku_id) " + "FROM inventory_item i WHERE i.sku_id=?",
                    Long.class, sku);
            assertThat(db.queryForObject("SELECT SUM(" + field + "_delta) FROM inventory_stock_ledger WHERE sku_id=?",
                    Long.class, sku)).as("%s ledger versus physical stock", field).isEqualTo(physical);
        }
        assertThat(reservationUnits(sku, "CONFIRMED")).isEqualTo(item.sold());
        assertThat(reservationUnits(sku, "RESERVED")).isEqualTo(item.reserved());
        assertThat(reservationUnits(sku, "RELEASED")).isEqualTo(11L);
    }

    @Test
    void reservationThatReadsTheOldModeStillUsesStockAfterCutoverCommits() throws Exception {
        long sku = 9802;
        inventoryService.addStock("fenced-stock", sku, 10);
        var sampled = new CountDownLatch(1);
        var switched = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            sampled.countDown();
            if (!switched.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("cutover did not commit");
            }
            return call.callRealMethod();
        }).when(inventoryRepository).reserveItem(sku, 2, InventoryMode.SINGLE_ROW);
        executor = Executors.newSingleThreadExecutor();
        var result = executor.submit(() -> inventoryService.reserve("fenced-reservation", sku, 2));
        try {
            assertThat(sampled.await(10, TimeUnit.SECONDS)).isTrue();
            inventoryService.initializeBuckets(sku, 2);
        } finally {
            switched.countDown();
        }
        var held = result.get(15, TimeUnit.SECONDS);
        assertThat(held.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(held.bucketNo()).isNotNull();
        assertThat(inventoryService.reserve("fenced-reservation", sku, 2).status()).isEqualTo(held.status());
        assertThat(inventoryService.get(sku).available()).isEqualTo(8);
    }

    @Test
    void migratedBucketStockIncludesLegacyRestocksAndKeepsItsOpeningLedger() {
        long sku = LegacyInventoryFixture.SKU;
        var initial = inventoryService.get(sku);
        assertThat(List.of(initial.total(), initial.reserved(), initial.sold(), initial.available()))
                .containsExactly(100L, 14L, 18L, 68L);
        assertThat(inventoryService.buckets(sku)).extracting(InventoryBucket::total).containsExactly(50L, 30L);
        inventoryService.release("old-base-hold");
        inventoryService.release("old-base-hold");
        inventoryService.confirm("old-b0-hold");
        inventoryService.confirm("old-b0-hold");
        inventoryService.addStock("old-restock", sku, 3);
        inventoryService.addStock("old-restock", sku, 3);
        assertThat(inventoryService.reserve("old-resale", sku, 8).bucketNo()).isNull();
        inventoryService.confirm("old-resale");
        var stock = inventoryService.get(sku);
        assertThat(List.of(stock.total(), stock.reserved(), stock.sold(), stock.available())).containsExactly(103L, 4L,
                28L, 71L);
        var ledger = inventoryRepository.findStockLedger(sku, 32);
        assertThat(ledger).filteredOn(e -> e.operation() == InventoryLedgerOperation.MIGRATION_BASELINE).singleElement()
                .satisfies(e -> assertThat(List.of(e.totalDelta(), e.reservedDelta(), e.soldDelta()))
                        .containsExactly(100L, 14L, 18L));
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::totalDelta).sum()).isEqualTo(stock.total());
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::reservedDelta).sum())
                .isEqualTo(reservationUnits(sku, "RESERVED"));
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::soldDelta).sum())
                .isEqualTo(reservationUnits(sku, "CONFIRMED"));
    }

    @Test
    void concurrentFirstRestocksCreateOneItemAndKeepBothLedgerEntries() throws Exception {
        long sku = 9803;
        var missing = new java.util.concurrent.CyclicBarrier(2);
        org.mockito.Mockito.doAnswer(call -> {
            missing.await(10, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(inventoryRepository).ensureItem(sku);
        executor = Executors.newFixedThreadPool(2);
        race(List.of(() -> inventoryService.addStock("first-left", sku, 3),
                () -> inventoryService.addStock("first-right", sku, 4)));
        assertThat(inventoryService.get(sku).total()).isEqualTo(7);
        assertThat(inventoryService.addStock("first-left", sku, 3).total()).isEqualTo(7);
        assertThat(inventoryRepository.findStockLedger(sku, 8)).hasSize(2);
    }

    @Test
    void stockMutationsAndJoinedSnapshotUseTheSelectedPhysicalTables() {
        long sku = 9806;
        var tables = java.util.Map.of("inventory_item", "inventory_item_17", "inventory_bucket", "inventory_bucket_17",
                "inventory_reservation", "inventory_reservation_17");
        inventoryService.addStock("logical-seed", sku, 99);
        tables.forEach((logical, physical) -> db.execute("CREATE TABLE " + physical + " LIKE " + logical));
        var placement = new com.emall.common.sharding.ShardRoutingDecision("inventory_item", sku, 17, "cell-a",
                "emall_inventory", 0, tables);
        try (var ignored = com.emall.common.sharding.ShardContext.use(placement)) {
            inventoryService.addStock("physical-seed", sku, 12);
            inventoryService.initializeBuckets(sku, 2);
            var reserved = inventoryService.reserve("physical-hold", sku, 3);
            assertThat(reserved.bucketNo()).isNotNull();
            inventoryService.confirm(reserved.requestId());
            var view = inventoryService.get(sku);
            assertThat(List.of(view.total(), view.sold(), view.available())).containsExactly(12L, 3L, 9L);
        }
        assertThat(inventoryService.get(sku).available()).isEqualTo(99);
        assertThat(db.queryForObject("SELECT SUM(sold) FROM inventory_bucket_17 WHERE sku_id=?", Long.class, sku))
                .isEqualTo(3L);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE sku_id=?", Long.class, sku))
                .isZero();
    }

    private long reservationUnits(long sku, String status) {
        return db.queryForObject("SELECT SUM(quantity) FROM inventory_reservation WHERE sku_id=? AND status=?",
                Long.class, sku, status);
    }

    private void race(List<Runnable> work) throws Exception {
        var ready = new CountDownLatch(work.size());
        var start = new CountDownLatch(1);
        var futures = work.stream().map(task -> executor.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("workers failed to rendezvous");
            }
            task.run();
            return null;
        })).toList();
        try {
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            start.countDown();
        }
        for (var future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }
    }

    @Test
    void baseStockReleasedAfterCutoverCanBeSoldAgain() {
        InventoryCutoverContract.verify(inventoryService, inventoryRepository, 9701);
    }

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void lateReservationInsertRollsBackStockWithoutOverwritingCancellation() {
        var tx = new TransactionTemplate(transactionManager);
        long sku = 9901L;
        String key = "late-reserve";
        inventoryRepository.saveItem(new InventoryItem(sku, 10, 0, 0, Instant.now()));
        inventoryRepository.saveReservation(InventoryReservation.cancelledBeforeReserve(key, sku));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assertThat(inventoryRepository.reserveItem(sku, 2, InventoryMode.SINGLE_ROW)).isTrue();
            inventoryRepository
                    .saveReservation(InventoryReservation.reserved(key, sku, 2, null, Instant.now().plusSeconds(60)));
        })).isInstanceOf(DuplicateKeyException.class);
        assertThat(inventoryRepository.findItem(sku).orElseThrow().available()).isEqualTo(10);
        assertThat(inventoryRepository.findReservation(key).orElseThrow().cancellationFence()).isTrue();
    }

    @Autowired
    private AggregateVersionGuard aggregateVersionGuard;

    private ExecutorService executor;

    @AfterEach
    void shutdownExecutor() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    @Transactional
    void preservesLegacyReservationsWhenSwitchingToBucketedInventory() {
        long skuId = 9_001L;
        InventoryItem item = inventoryRepository.saveItem(new InventoryItem(skuId, 100, 0, 0, Instant.now()));
        assertThat(inventoryRepository.reserveItem(skuId, 20, InventoryMode.SINGLE_ROW)).isTrue();

        item = inventoryRepository.findItemForUpdate(skuId).orElseThrow();
        List<InventoryBucket> buckets = List.of(new InventoryBucket(skuId, 0, 40, 0, 0, Instant.now()),
                new InventoryBucket(skuId, 1, 40, 0, 0, Instant.now()));
        assertThat(inventoryRepository.initializeBuckets(item, buckets)).isTrue();
        assertThat(inventoryRepository.addBucketStock(skuId, 1, 25)).isTrue();

        InventoryStockSummary summary = inventoryRepository.summarizeBuckets(skuId);
        InventoryItem aggregate = inventoryRepository.findItem(skuId).orElseThrow().aggregate(summary);
        assertThat(aggregate.mode()).isEqualTo(InventoryMode.BUCKETED);
        assertThat(aggregate.total()).isEqualTo(125);
        assertThat(aggregate.reserved()).isEqualTo(20);
        assertThat(aggregate.available()).isEqualTo(105);

        assertThat(inventoryRepository.confirmItem(skuId, 20)).isTrue();
        aggregate = inventoryRepository.findItem(skuId).orElseThrow()
                .aggregate(inventoryRepository.summarizeBuckets(skuId));
        assertThat(aggregate.total()).isEqualTo(125);
        assertThat(aggregate.reserved()).isZero();
        assertThat(aggregate.sold()).isEqualTo(20);

        InventoryStockLedger ledger = new InventoryStockLedger("it-ledger-1", skuId, "it-request-1",
                InventoryLedgerOperation.STOCK_CONFIRMED, null, 0, -20, 20, Instant.now());
        assertThat(inventoryRepository.appendStockLedger(ledger)).isTrue();
        assertThat(inventoryRepository.appendStockLedger(ledger)).isFalse();
        assertThat(inventoryRepository.findStockLedger(skuId, 10)).singleElement().satisfies(stored -> {
            assertThat(stored.ledgerId()).isEqualTo(ledger.ledgerId());
            assertThat(stored.requestId()).isEqualTo(ledger.requestId());
            assertThat(stored.operation()).isEqualTo(ledger.operation());
            assertThat(stored.reservedDelta()).isEqualTo(-20);
            assertThat(stored.soldDelta()).isEqualTo(20);
        });
    }

    @Test
    void appliesConcurrentBucketRestocksWithoutLostUpdates() {
        long skuId = 9_002L;
        inventoryRepository.saveItem(new InventoryItem(skuId, 0, 0, 0, InventoryMode.BUCKETED, 1, Instant.now()));
        inventoryRepository.saveBucket(new InventoryBucket(skuId, 0, 0, 0, 0, Instant.now()));
        executor = Executors.newFixedThreadPool(12);

        List<CompletableFuture<Boolean>> updates =
                java.util.stream.IntStream.range(0, 100).mapToObj(ignored -> CompletableFuture
                        .supplyAsync(() -> inventoryRepository.addBucketStock(skuId, 0, 1), executor)).toList();
        CompletableFuture.allOf(updates.toArray(CompletableFuture[]::new)).join();

        assertThat(updates).allSatisfy(update -> assertThat(update.join()).isTrue());
        assertThat(inventoryRepository.summarizeBuckets(skuId).total()).isEqualTo(100);
    }

    @Test
    void allocatesAggregateVersionsAndClaimsOnlyTheAggregateHead() {
        OutboxEvent first = outboxRepository.save(inventoryEvent("it-event-1"));
        OutboxEvent second = outboxRepository.save(inventoryEvent("it-event-2"));
        Instant now = Instant.now().plusSeconds(1);

        assertThat(first.aggregateVersion()).isOne();
        assertThat(second.aggregateVersion()).isEqualTo(2);
        OutboxEvent claimed = outboxRepository.claimPublishable("it-owner", now, Duration.ofSeconds(30), 10).stream()
                .filter(event -> "it-ordering".equals(event.aggregateId())).findFirst().orElseThrow();
        assertThat(claimed.eventId()).isEqualTo("it-event-1");
        assertThat(outboxRepository.finishClaim("stale-owner", claimed.published())).isFalse();
        assertThat(outboxRepository.finishClaim("it-owner", claimed.published())).isTrue();

        assertThat(outboxRepository.claimPublishable("it-owner", now.plusSeconds(1), Duration.ofSeconds(30), 10))
                .filteredOn(event -> "it-ordering".equals(event.aggregateId())).singleElement()
                .extracting(OutboxEvent::eventId).isEqualTo("it-event-2");
    }

    @Test
    void persistsConsumerAggregateVersionWithCompareAndSetSemantics() {
        OutboxEvent versionOne = inventoryEvent("it-consume-1").withAggregateVersion(1);
        OutboxEvent versionTwo = inventoryEvent("it-consume-2").withAggregateVersion(2);
        OutboxEvent versionThree = inventoryEvent("it-consume-3").withAggregateVersion(3);

        assertThat(aggregateVersionGuard.tryAdvance("inventory-it", versionOne).accepted()).isTrue();
        assertThatThrownBy(() -> aggregateVersionGuard.tryAdvance("inventory-it", versionThree))
                .isInstanceOf(EventVersionGapException.class);
        assertThat(aggregateVersionGuard.tryAdvance("inventory-it", versionTwo).accepted()).isTrue();
        assertThat(aggregateVersionGuard.tryAdvance("inventory-it", versionOne).accepted()).isFalse();
        assertThat(aggregateVersionGuard.tryAdvance("inventory-it", versionThree).accepted()).isTrue();
    }

    private OutboxEvent inventoryEvent(String eventId) {
        InventoryReservationEventPayload payload =
                new InventoryReservationEventPayload("it-ordering", 9003L, 1, 0, "RESERVED");
        return OutboxEvent.create(eventId, "InventoryReservation", "it-ordering", EventTypes.INVENTORY_RESERVED,
                "inventory", "1.0.0", payload);
    }
}
