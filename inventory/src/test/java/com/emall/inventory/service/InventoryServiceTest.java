package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.inventory.domain.InventoryBucket;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryLedgerOperation;
import com.emall.inventory.domain.InventoryMode;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.domain.ReservationStatus;
import com.emall.inventory.repository.InMemoryInventoryRepository;
import com.emall.inventory.repository.InMemoryOutboxRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class InventoryServiceTest {
    private final InMemoryOutboxRepository outboxRepository = new InMemoryOutboxRepository();
    private final InMemoryInventoryRepository inventoryRepository = new InMemoryInventoryRepository();
    private final InventoryService inventoryService =
            new InventoryService(inventoryRepository, outboxRepository, new SnowflakeIdGenerator(2));

    @Test
    void baseStockReleasedAfterCutoverCanBeSoldAgain() {
        InventoryCutoverContract.verify(inventoryService, inventoryRepository, 9701);
    }

    @Test
    void repeatedBaseWriteMissesReturnRetryableBusyWithoutRecordingARejection() {
        var repository = org.mockito.Mockito.spy(inventoryRepository);
        var service = new InventoryService(repository, outboxRepository, new SnowflakeIdGenerator(2));
        service.addStock("retry-seed", 9703, 4);
        org.mockito.Mockito.doReturn(false).when(repository).reserveItem(9703, 2, InventoryMode.SINGLE_ROW);
        assertThatThrownBy(() -> service.reserve("retry-hold", 9703, 2)).isInstanceOfSatisfying(
                com.emall.common.exception.BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(com.emall.common.api.ErrorCode.SYSTEM_BUSY));
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(2)).reserveItem(9703, 2,
                InventoryMode.SINGLE_ROW);
        assertThat(repository.findReservation("retry-hold")).isEmpty();
        assertThat(service.get(9703).available()).isEqualTo(4);
    }

    @Test
    void productionRequiresOptInForNewSplitHoldsButCanAlwaysSettleExistingOnes() {
        long sku = 9705;
        inventoryService.addStock("seed", sku, 10);
        inventoryService.initializeBuckets(sku, 2);
        var production = new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=production", "emall.storage=memory")
                .withInitializer(new ConfigDataApplicationContextInitializer()).withBean(InventoryService.class,
                        () -> new InventoryService(inventoryRepository, outboxRepository, new SnowflakeIdGenerator(2)));
        production.run(context -> {
            var service = context.getBean(InventoryService.class);
            assertThatThrownBy(() -> service.reserve("upgrade", sku, 6)).isInstanceOfSatisfying(
                    com.emall.common.exception.BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(com.emall.common.api.ErrorCode.SYSTEM_BUSY));
            assertThat(inventoryRepository.findReservation("upgrade")).isEmpty();
            assertThat(service.get(sku).available()).isEqualTo(10);
        });
        production.withPropertyValues("EMALL_INVENTORY_SPLIT_RESERVATIONS_ENABLED=true").run(context -> {
            var service = context.getBean(InventoryService.class);
            assertThat(service.reserve("upgrade", sku, 6).split()).isTrue();
        });
        production.run(context -> {
            var service = context.getBean(InventoryService.class);
            assertThat(service.cancelMatching("upgrade", sku, 6).status()).isEqualTo(ReservationStatus.RELEASED);
            assertThat(service.get(sku).available()).isEqualTo(10);
        });
    }

    @Test
    void invalidBucketsCannotReceiveStockOrBecomeReservations() {
        long sku = 9704;
        inventoryService.addStock("seed", sku, 10);
        inventoryService.initializeBuckets(sku, 2);
        var repository = org.mockito.Mockito.spy(inventoryRepository);
        var service = new InventoryService(repository, outboxRepository, new SnowflakeIdGenerator(2));
        var first = inventoryService.buckets(sku).get(0);
        var ledger = inventoryRepository.findStockLedger(sku, 10);
        for (var bad : List.of(first, new InventoryBucket(sku, -1, 5, 0, 0, Instant.now()),
                new InventoryBucket(sku, 256, 5, 0, 0, Instant.now()),
                new InventoryBucket(sku + 1, 1, 5, 0, 0, Instant.now()))) {
            org.mockito.Mockito.doReturn(List.of(first, bad)).when(repository).findBuckets(sku);
            String id = "invalid-" + bad.skuId() + "-" + bad.bucketNo();
            assertThatThrownBy(() -> service.reserve(id, sku, 1)).hasMessageContaining("invalid stock bucket");
            assertThatThrownBy(() -> service.addStock(id, sku, 1)).hasMessageContaining("invalid stock bucket");
            assertThat(repository.findReservation(id)).isEmpty();
        }
        assertThat(inventoryService.get(sku).available()).isEqualTo(10);
        assertThat(inventoryRepository.findStockLedger(sku, 10)).isEqualTo(ledger);
        assertThat(drainOutbox()).isEmpty();
    }

    @Test
    void invalidReservationQuantityDoesNotChangeInventory() {
        inventoryService.addStock("seed", 9702, 1);
        assertThatThrownBy(() -> inventoryService.reserve("invalid", 9702, -1))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
        assertThat(inventoryRepository.findReservation("invalid")).isEmpty();
        assertThat(inventoryService.get(9702).available()).isOne();
    }

    @Test
    void checkedWritesRejectMismatchedCommandsBeforeChangingBucketStock() {
        inventoryService.addStock("seed", 30001, 16);
        inventoryService.initializeBuckets(30001, 2);
        var held = inventoryService.reserve("held", 30001, 3);
        var buckets = inventoryService.buckets(30001);
        for (int wrong : new int[]{0, 1, 4}) {
            assertThatThrownBy(() -> inventoryService.confirmMatching("held", 30001, wrong))
                    .hasMessageContaining("quantity");
            assertThatThrownBy(() -> inventoryService.cancelMatching("held", 30001, wrong))
                    .hasMessageContaining("quantity");
        }
        assertThatThrownBy(() -> inventoryService.confirmMatching("held", 30002, 3)).hasMessageContaining("SKU");
        assertThatThrownBy(() -> inventoryService.cancelMatching("held", 30002, 3))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
        assertThat(inventoryService.reservation("held")).isEqualTo(held);
        assertThat(inventoryService.buckets(30001)).isEqualTo(buckets);
        assertThat(inventoryService.confirmMatching("held", 30001, 3).status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThatThrownBy(() -> inventoryService.confirmMatching("held", 30001, 2)).hasMessageContaining("quantity");
        assertThat(inventoryService.confirmMatching("held", 30001, 3).status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(inventoryService.get(30001).sold()).isEqualTo(3);
    }

    @Test
    void onlyAValidCancellationCanCreateAnEarlyFence() {
        assertThatThrownBy(() -> inventoryService.cancelMatching("late", 30001, 0)).hasMessageContaining("quantity");
        assertThat(inventoryRepository.findReservation("late")).isEmpty();
        var fence = inventoryService.cancelMatching("late", 30001, 3);
        assertThat(fence.cancellationFence()).isTrue();
        assertThat(inventoryService.reserve("late", 30001, 3)).isEqualTo(fence);
        assertThat(inventoryService.confirmMatching("late", 30001, 3)).isEqualTo(fence);
        assertThat(inventoryService.cancelMatching("late", 30001, 3)).isEqualTo(fence);
    }

    @Test
    void durableCancellationBeforeOrAfterReservationPreventsReplay() {
        inventoryService.addStock("seed", 30001, 8);
        assertThat(inventoryService.cancelReservation("late", 30001).cancellationFence()).isTrue();
        assertThat(inventoryService.reserve("late", 30001, 3).status()).isEqualTo(ReservationStatus.RELEASED);
        inventoryService.reserve("early", 30001, 3);
        inventoryService.cancelReservation("early", 30001);
        inventoryService.cancelReservation("early", 30001);
        assertThat(inventoryService.reserve("early", 30001, 3).status()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(inventoryService.get(30001).available()).isEqualTo(8);
    }

    @Test
    void aSplitReservationReturnsEachUnitToItsOriginalBucketAndEmitsOneEventPerTransition() throws Exception {
        long sku = 9710;
        inventoryService.addStock("split-seed", sku, 10);
        inventoryService.initializeBuckets(sku, 2);

        var held = inventoryService.reserve("split-hold", sku, 6);
        assertThat(held.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(inventoryService.reserve("split-hold", sku, 6)).isEqualTo(held);
        assertThat(inventoryService.get(sku).available()).isEqualTo(4);
        assertThat(inventoryService.buckets(sku)).extracting(b -> b.reserved()).containsExactlyInAnyOrder(5L, 1L);
        assertThat(inventoryService.reserve("over-capacity", sku, 5).status()).isEqualTo(ReservationStatus.REJECTED);
        assertThatThrownBy(() -> inventoryService.cancelMatching("split-hold", sku, 5))
                .hasMessageContaining("quantity");
        assertThat(inventoryService.get(sku).reserved()).isEqualTo(6);
        inventoryService.initializeBuckets(sku, 4);
        inventoryService.cancelMatching("split-hold", sku, 6);
        inventoryService.release("split-hold");
        assertThat(inventoryService.confirm("split-hold").status()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(inventoryService.buckets(sku)).extracting(b -> b.available()).containsExactly(5L, 5L, 0L, 0L);

        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        assertThat(json.valueToTree(held).path("bucketNo").isNull()).isTrue();
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("inventory.reserved",
                "inventory.released");
    }

    @Test
    void distributesReservationsBeforeTheFirstBucketIsExhausted() {
        inventoryService.addStock("stock-hot", 30001L, 400);
        inventoryService.initializeBuckets(30001L, 4);
        assertThat(java.util.stream.IntStream.range(0, 16)
                .mapToObj(i -> inventoryService.reserve("hot-" + i, 30001L, 1).bucketNo()).distinct().count())
                .isEqualTo(4);
        inventoryService.release("hot-0");
        assertThat(inventoryService.confirm("hot-0").status()).isEqualTo(ReservationStatus.RELEASED);
    }

    @Test
    void shouldReserveAndConfirmBucketedInventory() {
        inventoryService.addStock("stock-001", 30001L, 20);
        inventoryService.initializeBuckets(30001L, 4);

        InventoryReservation reserved = inventoryService.reserve("reserve-001", 30001L, 3);
        InventoryReservation confirmed = inventoryService.confirm("reserve-001");

        assertThat(reserved.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(reserved.bucketNo()).isNotNull();
        assertThat(confirmed.status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(drainOutbox()).hasSize(2).extracting(OutboxEvent::aggregateVersion).containsExactly(1L, 2L);
    }

    @Test
    void shouldRejectWhenStockIsInsufficient() {
        inventoryService.addStock("stock-002", 30001L, 2);

        InventoryReservation reservation = inventoryService.reserve("reserve-002", 30001L, 3);

        assertThat(reservation.status()).isEqualTo(ReservationStatus.REJECTED);
        assertThat(reservation.reason()).isEqualTo("INSUFFICIENT_STOCK");
    }

    @Test
    void shouldNotDuplicateStockWhenBucketsAreInitializedAgain() {
        inventoryService.addStock("stock-003", 30002L, 20);

        inventoryService.initializeBuckets(30002L, 4);
        inventoryService.initializeBuckets(30002L, 6);

        long bucketedTotal = inventoryService.buckets(30002L).stream().mapToLong(bucket -> bucket.total()).sum();
        assertThat(bucketedTotal).isEqualTo(20);
        assertThat(inventoryService.buckets(30002L)).hasSize(6);
    }

    @Test
    void shouldReleaseBucketedReservationAndRestoreAvailableStock() {
        inventoryService.addStock("stock-004", 30004L, 20);
        inventoryService.initializeBuckets(30004L, 4);
        InventoryReservation reserved = inventoryService.reserve("reserve-004", 30004L, 3);

        InventoryReservation released = inventoryService.release("reserve-004");

        assertThat(reserved.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(released.status()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(inventoryService.buckets(30004L).stream().mapToLong(bucket -> bucket.reserved()).sum()).isZero();
        assertThat(inventoryService.buckets(30004L).stream().mapToLong(bucket -> bucket.available()).sum())
                .isEqualTo(20);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).contains("inventory.reserved",
                "inventory.released");
    }

    @Test
    void shouldRejectSameRequestIdWithDifferentReservePayload() {
        inventoryService.addStock("stock-005", 30003L, 20);
        inventoryService.reserve("reserve-003", 30003L, 1);

        assertThatThrownBy(() -> inventoryService.reserve("reserve-003", 30003L, 2))
                .hasMessageContaining("idempotency key already used");
    }

    @Test
    void shouldKeepBucketedStockAsOneAggregatedLedger() {
        long skuId = 30005L;
        inventoryService.addStock("stock-ledger-1", skuId, 20);
        inventoryService.initializeBuckets(skuId, 4);
        inventoryService.reserve("reserve-ledger-1", skuId, 3);
        inventoryService.confirm("reserve-ledger-1");

        InventoryItem afterRestock = inventoryService.addStock("stock-ledger-2", skuId, 5);

        assertThat(afterRestock.mode()).isEqualTo(InventoryMode.BUCKETED);
        assertThat(afterRestock.total()).isEqualTo(25);
        assertThat(afterRestock.reserved()).isZero();
        assertThat(afterRestock.sold()).isEqualTo(3);
        assertThat(afterRestock.available()).isEqualTo(22);
        assertThat(inventoryService.buckets(skuId).stream().mapToLong(bucket -> bucket.total()).sum()).isEqualTo(25);
        assertThat(inventoryRepository.findStockLedger(skuId, 20)).extracting(entry -> entry.operation())
                .containsExactlyInAnyOrder(InventoryLedgerOperation.STOCK_ADDED,
                        InventoryLedgerOperation.BUCKETS_ACTIVATED, InventoryLedgerOperation.STOCK_RESERVED,
                        InventoryLedgerOperation.STOCK_CONFIRMED, InventoryLedgerOperation.STOCK_ADDED);
    }

    @Test
    void shouldPreserveSingleRowReservationWhenBucketsAreActivated() {
        long skuId = 30006L;
        inventoryService.addStock("stock-transition", skuId, 20);
        InventoryReservation reservation = inventoryService.reserve("reserve-before-buckets", skuId, 3);

        inventoryService.initializeBuckets(skuId, 4);
        inventoryService.confirm(reservation.requestId());

        InventoryItem item = inventoryService.get(skuId);
        assertThat(item.mode()).isEqualTo(InventoryMode.BUCKETED);
        assertThat(item.total()).isEqualTo(20);
        assertThat(item.reserved()).isZero();
        assertThat(item.sold()).isEqualTo(3);
        assertThat(item.available()).isEqualTo(17);
    }

    @Test
    void shouldApplyStockRequestOnlyOnce() {
        long skuId = 30007L;

        inventoryService.addStock("stock-idempotent", skuId, 7);
        InventoryItem replayed = inventoryService.addStock("stock-idempotent", skuId, 7);

        assertThat(replayed.total()).isEqualTo(7);
        assertThat(inventoryService.get(skuId).total()).isEqualTo(7);
        assertThat(inventoryRepository.findStockLedger(skuId, 10)).hasSize(1);
    }

    @Test
    void shouldRejectStockRequestIdReusedWithDifferentQuantity() {
        long skuId = 30008L;
        inventoryService.addStock("stock-conflict", skuId, 7);

        assertThatThrownBy(() -> inventoryService.addStock("stock-conflict", skuId, 8))
                .hasMessageContaining("idempotency key already used");
    }

    private List<OutboxEvent> drainOutbox() {
        List<OutboxEvent> drained = new ArrayList<>();
        Instant now = Instant.now().plusSeconds(1);
        while (true) {
            List<OutboxEvent> claimed =
                    outboxRepository.claimPublishable("inventory-test", now, Duration.ofSeconds(30), 100);
            if (claimed.isEmpty()) {
                return List.copyOf(drained);
            }
            claimed.forEach(event -> {
                drained.add(event);
                assertThat(outboxRepository.finishClaim(event.claimedBy(), event.published())).isTrue();
            });
        }
    }
}
