package com.emall.inventory.service;

import com.emall.inventory.domain.InventoryBucket;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryLedgerOperation;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.domain.InventoryStockLedger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

record StockAllocation(Integer bucketNo, int quantity) {
    private static final Comparator<StockAllocation> WRITE_ORDER =
            Comparator.comparing(StockAllocation::bucketNo, Comparator.nullsFirst(Comparator.naturalOrder()));

    static List<StockAllocation> split(InventoryItem base, List<InventoryBucket> buckets, int quantity, int start) {
        long available = base.available() + buckets.stream().mapToLong(InventoryBucket::available).sum();
        if (available < quantity) {
            return List.of();
        }

        // Prefer full buckets, rotate ties by request, then lock in physical order.
        var candidates = new ArrayList<StockAllocation>();
        for (int i = 0; i < buckets.size(); i++) {
            var bucket = buckets.get((start + i) % buckets.size());
            if (bucket.available() > 0) {
                candidates.add(new StockAllocation(bucket.bucketNo(), Math.toIntExact(bucket.available())));
            }
        }
        if (base.available() > 0) {
            candidates.add(new StockAllocation(null, Math.toIntExact(base.available())));
        }
        candidates.sort(Comparator.comparingInt(StockAllocation::quantity).reversed());
        var parts = new ArrayList<StockAllocation>();
        int remaining = quantity;
        for (var candidate : candidates) {
            int take = Math.min(remaining, candidate.quantity());
            parts.add(new StockAllocation(candidate.bucketNo(), take));
            remaining -= take;
            if (remaining == 0) {
                break;
            }
        }
        parts.sort(WRITE_ORDER);
        return parts;
    }

    static List<StockAllocation> restore(InventoryReservation reservation, List<InventoryStockLedger> entries) {
        var parts = new ArrayList<StockAllocation>();
        var seen = new HashSet<Integer>();
        int remaining = reservation.quantity();
        for (var entry : entries) {
            Integer bucket = entry.bucketNo();
            if (entry.skuId() != reservation.skuId() || !entry.requestId().equals(reservation.requestId())
                    || entry.operation() != InventoryLedgerOperation.STOCK_RESERVED || entry.totalDelta() != 0
                    || entry.soldDelta() != 0 || entry.reservedDelta() <= 0 || entry.reservedDelta() > remaining
                    || bucket != null && (bucket < 0 || bucket >= InventoryReservation.MAX_BUCKETS) || !seen.add(bucket)
                    || !entry.ledgerId().equals(ledgerId("reserve", entry.requestId(), bucket))) {
                throw new IllegalStateException("invalid split reservation ledger");
            }
            int amount = Math.toIntExact(entry.reservedDelta());
            parts.add(new StockAllocation(bucket, amount));
            remaining -= amount;
        }
        if (remaining != 0 || parts.size() < 2) {
            throw new IllegalStateException("incomplete split reservation ledger");
        }
        parts.sort(WRITE_ORDER);
        return parts;
    }

    static String ledgerId(String operation, String requestId, Integer bucketNo) {
        return "split:" + operation + ":" + (bucketNo == null ? "base" : bucketNo) + ":" + requestId;
    }
}
