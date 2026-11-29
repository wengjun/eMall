package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.inventory.domain.InventoryStockLedger;
import com.emall.inventory.domain.ReservationStatus;
import com.emall.inventory.repository.InventoryRepository;

public final class InventoryCutoverContract {
    private InventoryCutoverContract() {
    }

    public static void verify(InventoryService inventory, InventoryRepository repository, long sku) {
        inventory.addStock("cutover-seed", sku, 7);
        inventory.reserve("cutover-before", sku, 7);
        inventory.initializeBuckets(sku, 2);
        inventory.initializeBuckets(sku, 4);
        inventory.release("cutover-before");
        assertThat(inventory.get(sku).available()).isEqualTo(7);
        var reservation = inventory.reserve("cutover-after", sku, 7);
        assertThat(reservation.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(reservation.bucketNo()).isNull();
        assertThat(inventory.confirm(reservation.requestId()).status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(inventory.confirm(reservation.requestId()).status()).isEqualTo(ReservationStatus.CONFIRMED);
        var item = inventory.get(sku);
        var ledger = repository.findStockLedger(sku, 32);
        assertThat(item.available()).isZero();
        assertThat(item.sold()).isEqualTo(7);
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::totalDelta).sum()).isEqualTo(item.total());
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::reservedDelta).sum()).isEqualTo(item.reserved());
        assertThat(ledger.stream().mapToLong(InventoryStockLedger::soldDelta).sum()).isEqualTo(item.sold());
    }
}
