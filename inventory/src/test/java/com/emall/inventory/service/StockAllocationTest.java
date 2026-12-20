package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.inventory.domain.InventoryBucket;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryLedgerOperation;
import com.emall.inventory.domain.InventoryMode;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.domain.InventoryStockLedger;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class StockAllocationTest {
    private static final Instant NOW = Instant.parse("2026-10-01T00:00:00Z");

    @Test
    void choosesTheFewestStripesAndReplaysThemInLockOrder() {
        var base = new InventoryItem(1, 2, 1, 0, InventoryMode.BUCKETED, 1, NOW);
        var buckets = List.of(new InventoryBucket(1, 0, 7, 1, 0, NOW), new InventoryBucket(1, 1, 6, 0, 0, NOW),
                new InventoryBucket(1, 2, 12, 3, 1, NOW));
        var plan = StockAllocation.split(base, buckets, 13, 1);
        assertThat(plan).containsExactly(new StockAllocation(1, 5), new StockAllocation(2, 8));
        var held = InventoryReservation.reserved("hold", 1, 13, InventoryReservation.SPLIT_BUCKET, NOW);
        assertThat(StockAllocation.restore(held, List.of(entry(1, 2, 8), entry(1, 1, 5)))).isEqualTo(plan);
        assertThat(StockAllocation.split(base, buckets, 22, 0)).isEmpty();
    }

    @Test
    void supportsAllBucketsAndTheBaseWithoutTruncatingARequestId() {
        var base = new InventoryItem(1, 1, 0, 0, InventoryMode.BUCKETED, 1, NOW);
        var buckets = IntStream.range(0, InventoryReservation.MAX_BUCKETS)
                .mapToObj(i -> new InventoryBucket(1, i, 1, 0, 0, NOW)).toList();
        int units = buckets.size() + 1;
        var plan = StockAllocation.split(base, buckets, units, 131);
        assertThat(plan).hasSize(units).startsWith(new StockAllocation(null, 1)).endsWith(new StockAllocation(255, 1));
        var entries = plan.stream().map(p -> entry(1, p.bucketNo(), 1)).toList();
        var held = InventoryReservation.reserved("hold", 1, units, InventoryReservation.SPLIT_BUCKET, NOW);
        assertThat(StockAllocation.restore(held, entries)).isEqualTo(plan);
        assertThat(StockAllocation.ledgerId("confirm", "h".repeat(128), 255)).hasSizeLessThanOrEqualTo(192);
    }

    @Test
    void refusesCorruptAllocationsEvenWhenTheirSumMatches() {
        var held = InventoryReservation.reserved("hold", 1, 6, InventoryReservation.SPLIT_BUCKET, NOW);
        for (var bad : List.of(entry(1, 0, 1), entry(1, -1, 1), entry(1, 256, 1), entry(2, 1, 1), entry(1, 1, 0),
                entry(1, 1, 2), entry(1, 1, Long.MAX_VALUE))) {
            assertThatThrownBy(() -> StockAllocation.restore(held, List.of(entry(1, 0, 5), bad)))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> StockAllocation.restore(held, List.of(entry(1, 0, 6))))
                .isInstanceOf(IllegalStateException.class);
    }

    private InventoryStockLedger entry(long sku, Integer bucket, long units) {
        return new InventoryStockLedger(StockAllocation.ledgerId("reserve", "hold", bucket), sku, "hold",
                InventoryLedgerOperation.STOCK_RESERVED, bucket, 0, units, 0, NOW);
    }
}
